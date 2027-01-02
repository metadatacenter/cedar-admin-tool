package org.metadatacenter.admin.task.importexport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.metadatacenter.admin.SchemaContexts;
import org.metadatacenter.admin.task.importexport.ValueConstraintImportValidator.ValidationResult;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.ModelNodeNames;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for the refusals of {@link ValueConstraintImportValidator} on corrupt archives, malformed graph
 * nodes and arcs, broken revision links and malformed bindings. Each refusal must name the offending archive.
 */
class MalformedArchiveTest {

  private static final String VC_ID = "https://repo.metadatacenter.org/value-constraints/60000000-0000-4000-8000-000000000001";
  private static final String VC_NEXT_ID = "https://repo.metadatacenter.org/value-constraints/60000000-0000-4000-8000-000000000002";
  private static final String VC_ABSENT_ID = "https://repo.metadatacenter.org/value-constraints/60000000-0000-4000-8000-000000000099";
  private static final String FIELD_ID = "https://repo.metadatacenter.org/template-fields/70000000-0000-4000-8000-000000000001";
  private static final String USER_ID = "https://metadatacenter.org/users/80000000-0000-4000-8000-000000000001";
  private static final String PUBLISHED = BiboStatus.PUBLISHED.getValue();
  private static final String DRAFT = BiboStatus.DRAFT.getValue();
  private static final String DOID_4 = "http://purl.obolibrary.org/obo/DOID_4";
  private static final String NO_NODE = "it holds no graph node of a folder, field, element, template, instance or value-constraint";

  @TempDir
  Path tempDir;

  // ---------------------------------------------------------------------------------------------------------------
  // Corrupt ZIP entries and graph nodes

  static Stream<Arguments> corruptArchives() {
    String folder = q("{'resourceType':'folder'}");
    String vc = q("{'resourceType':'value-constraint'}");
    String field = q("{'resourceType':'field'}");
    return Stream.of(
        Arguments.of("no node entry", entries(null, "{}", "[]"), NO_NODE),
        Arguments.of("truncated node JSON", entries("{", null, null), "it cannot be read"),
        Arguments.of("empty node entry", entries("", null, null), NO_NODE),
        Arguments.of("node is JSON null", entries("null", null, null), NO_NODE),
        Arguments.of("node is an array", entries("[]", null, null), NO_NODE),
        Arguments.of("node lacks resourceType", entries("{}", null, null), NO_NODE),
        Arguments.of("numeric resourceType", entries(q("{'resourceType':7}"), null, null), NO_NODE),
        Arguments.of("unknown resourceType", entries(q("{'resourceType':'spreadsheet'}"), null, null), NO_NODE),
        Arguments.of("user node in a resource archive", entries(q("{'resourceType':'user'}"), null, null), NO_NODE),
        Arguments.of("truncated incoming arcs", entries(folder, null, "["), "it cannot be read"),
        Arguments.of("value constraint without document", entries(vc, null, null),
            "it holds no document for its value-constraint"),
        Arguments.of("value-constraint document is an array", entries(vc, "[]", null),
            "it holds no document for its value-constraint"),
        Arguments.of("truncated value-constraint document", entries(vc, q("{'a':"), null), "it cannot be read"),
        Arguments.of("instance without document", entries(q("{'resourceType':'instance'}"), null, null),
            "it holds no document for its instance"),
        Arguments.of("field without document", entries(field, null, null), "it holds no document for its field"),
        Arguments.of("truncated field document", entries(field, "{", null), "cannot check bound schemas"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("corruptArchives")
  void refusesCorruptArchive(String label, Map<String, String> entries, String expected) throws IOException {
    Path archive = zip("corrupt.zip", entries);

    assertRefused(ValueConstraintImportValidator.validateResourceArchives(List.of(archive)), archive, expected);
  }

  @Test
  void incompleteExportNamesEveryMissingBodyAndCannotScheduleEvenTheValidRevision() throws IOException {
    Path valid = archive("valid.zip", node(VC_ID, "1.0.0", PUBLISHED, null),
        stringDoc(VC_ID, "1.0.0", PUBLISHED, null));
    Path missing = zip("missing.zip", entries(write(node(VC_NEXT_ID, "1.1.0", DRAFT, VC_ID)), null, "[]"));
    Path empty = zip("empty.zip", entries(q("{'resourceType':'instance'}"), "null", "[]"));
    ValidationResult result = ValueConstraintImportValidator.validateResourceArchives(List.of(missing, valid, empty));
    assertRefused(result, missing, "it holds no document for its value-constraint");
    assertRefused(result, empty, "it holds no document for its instance");
    assertEquals(2, result.errors().size());
    assertEquals(List.of(valid), ValueConstraintImportValidator.validateResourceArchives(List.of(valid)).restoreOrder());
  }

  static Stream<Arguments> corruptAuxiliaryArchives() {
    String user = q("{'@id':'" + USER_ID + "'}");
    return Stream.of(
        Arguments.of("node is an array", entries("[]", "{}", null), false, "it holds no valid graph node"),
        Arguments.of("no node entry", entries(null, "{}", null), false, "it holds no valid graph node"),
        Arguments.of("truncated node JSON", entries("{", "{}", null), false, "it cannot be read"),
        Arguments.of("required content is an array", entries(user, "[]", null), true,
            "it holds no valid content document"),
        Arguments.of("arcs are an object", entries(user, "{}", "{}"), true, "incoming arcs must be a JSON array"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("corruptAuxiliaryArchives")
  void refusesCorruptAuxiliaryArchive(String label, Map<String, String> entries, boolean requireContent,
                                      String expected) throws IOException {
    Path archive = zip("aux.zip", entries);

    String error = ValueConstraintImportValidator.validateAuxiliaryArchive(archive, requireContent);

    assertNotNull(error, label);
    assertTrue(error.startsWith(archive + ": ") && error.contains(expected), error);
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Malformed incoming arcs

  static Stream<Arguments> malformedArcs() {
    String ok = "{'sourceId':'" + USER_ID + "','targetId':'" + FIELD_ID + "','label':'OWNS'}";
    String missing = "is missing sourceId, targetId or label";
    return Stream.of(
        Arguments.of(q("{}"), "incoming arcs must be a JSON array"),
        Arguments.of(q("'OWNS'"), "incoming arcs must be a JSON array"),
        Arguments.of(q("[" + ok + ",'OWNS']"), "incoming arc at index 1 is not an object"),
        Arguments.of(q("[" + ok + ",{'targetId':'" + FIELD_ID + "','label':'OWNS'}]"), "incoming arc at index 1 " + missing),
        Arguments.of(q("[{'sourceId':null,'targetId':'" + FIELD_ID + "','label':'OWNS'}]"), "incoming arc at index 0 " + missing),
        Arguments.of(q("[{'sourceId':'" + USER_ID + "','targetId':'  ','label':'OWNS'}]"), "incoming arc at index 0 " + missing),
        Arguments.of(q("[{'sourceId':'" + USER_ID + "','targetId':7,'label':'OWNS'}]"), "incoming arc at index 0 " + missing),
        Arguments.of(q("[{'sourceId':'" + USER_ID + "','targetId':'" + FIELD_ID + "'}]"), "incoming arc at index 0 " + missing),
        Arguments.of(q("[{'sourceId':'" + USER_ID + "','targetId':'" + FIELD_ID + "','label':5}]"), "incoming arc at index 0 " + missing),
        Arguments.of(q("[{'sourceId':'" + USER_ID + "','targetId':'" + FIELD_ID + "','label':''}]"), "incoming arc at index 0 " + missing),
        Arguments.of(q("[" + ok + "," + ok.replace("OWNS", "OWNED_BY_NOBODY") + "]"),
            "incoming arc at index 1 has unsupported relation label 'OWNED_BY_NOBODY'"));
  }

  @ParameterizedTest(name = "{1}: {0}")
  @MethodSource("malformedArcs")
  void refusesMalformedArcsInResourceAndAuxiliaryArchives(String arcs, String expected) throws IOException {
    Path resource = zip("folder.zip", entries(q("{'resourceType':'folder'}"), null, arcs));
    Path auxiliary = zip("user.zip", entries(q("{'@id':'" + USER_ID + "'}"), "{}", arcs));

    assertRefused(ValueConstraintImportValidator.validateResourceArchives(List.of(resource)), resource, expected);
    String auxiliaryError = ValueConstraintImportValidator.validateAuxiliaryArchive(auxiliary, true);
    assertNotNull(auxiliaryError);
    assertEquals(auxiliary + ": " + expected, auxiliaryError);
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Graph-node integrity, provenance and release pins of a standalone definition

  static Stream<Arguments> corruptDefinitions() {
    return Stream.of(
        // Graph node against document
        string("value-constraint graph node must carry a value-constraint IRI in @id", (n, d) -> n.put("@id", FIELD_ID)),
        string("graph node version '2.0.0' does not match document pav:version '1.0.0'", (n, d) -> n.put("pav:version", "2.0.0")),
        string("graph node version 'null' does not match", (n, d) -> n.remove("pav:version")),
        string("graph node publicationStatus '" + DRAFT + "' does not match document bibo:status '" + PUBLISHED + "'",
            (n, d) -> n.put("bibo:status", DRAFT)),
        string("invalid graph node previousVersion", (n, d) -> n.put("pav:previousVersion", 42)),
        string("invalid graph node previousVersion", (n, d) -> n.putObject("pav:previousVersion")),
        string("graph node previousVersion must be a value-constraint IRI, got '" + FIELD_ID + "'",
            (n, d) -> n.put("pav:previousVersion", FIELD_ID)),
        string("graph node previousVersion '" + VC_NEXT_ID + "' does not match document pav:previousVersion 'null'",
            (n, d) -> n.putObject("pav:previousVersion").put("id", VC_NEXT_ID)),
        string("document pav:previousVersion must be a string IRI", (n, d) -> d.put("pav:previousVersion", 7)),
        string("document pav:previousVersion must be a value-constraint IRI, got '" + FIELD_ID + "'", (n, d) -> {
          d.put("pav:previousVersion", FIELD_ID);
          n.put("pav:previousVersion", FIELD_ID);
        }),
        // Document envelope
        string("standalone value constraint requires schema:schemaVersion '1.7.0'",
            (n, d) -> d.put("schema:schemaVersion", "1.6.0")),
        string("must not contain '" + ModelNodeNames.JSON_SCHEMA_PROPERTIES + "'",
            (n, d) -> d.putObject(ModelNodeNames.JSON_SCHEMA_PROPERTIES)),
        string("must not contain '" + ModelNodeNames.VALUE_CONSTRAINT_REF + "'",
            (n, d) -> d.putObject(ModelNodeNames.VALUE_CONSTRAINT_REF).put("id", VC_ID).put("version", "1.0.0")),
        string("standalone value constraint must contain an object _valueConstraints",
            (n, d) -> d.putArray("_valueConstraints")),
        // Provenance
        string("provenance '" + ModelNodeNames.PAV_LAST_UPDATED_ON + "' must be an ISO 8601 date-time with an offset",
            (n, d) -> d.put(ModelNodeNames.PAV_LAST_UPDATED_ON, 1767225600)),
        string("provenance '" + ModelNodeNames.PAV_CREATED_ON + "' must be an ISO 8601 date-time with an offset",
            (n, d) -> d.put(ModelNodeNames.PAV_CREATED_ON, "2026-07-01T09:30:00")),
        string("provenance '" + ModelNodeNames.OSLC_MODIFIED_BY + "' must be an absolute IRI",
            (n, d) -> d.put(ModelNodeNames.OSLC_MODIFIED_BY, "http:no-authority")),
        string("provenance '" + ModelNodeNames.PAV_CREATED_BY + "' must be an absolute IRI",
            (n, d) -> d.put(ModelNodeNames.PAV_CREATED_BY, "not an iri")),
        string("provenance '" + ModelNodeNames.PAV_DERIVED_FROM + "' must be an absolute IRI",
            (n, d) -> d.put(ModelNodeNames.PAV_DERIVED_FROM, "relative/path")),
        // Coded rules and release pins
        coded("coded value constraint requires a non-empty _valueConstraints.values array", rules -> rules.remove("values")),
        coded("coded value constraint requires a non-empty _valueConstraints.values array", rules -> rules.putArray("values")),
        coded("coded value constraint requires a non-empty _valueConstraints.values array", rules -> rules.put("values", "CL")),
        coded("_valueConstraints.values[1] must be an object", rules -> values(rules).set(1, rules.textNode("neuron"))),
        coded("_valueConstraints.values[1] is missing 'type'", rules -> item(rules, 1).remove("type")),
        coded("unsupported coded entry type 'valueSet' at _valueConstraints.values[1]",
            rules -> item(rules, 1).put("type", "valueSet")),
        coded("unsupported coded entry type 'union' at _valueConstraints.values[1]",
            rules -> item(rules, 1).put("type", "union")),
        coded("retired per-source 'exclusions' at _valueConstraints.values[2]",
            rules -> item(rules, 2).putArray("exclusions").add(DOID_4)),
        coded("retired per-source 'exclusions' at _valueConstraints.exclude[0]",
            rules -> rules.putArray("exclude").add(ontologyOperand().set("exclusions", obj().arrayNode().add(DOID_4)))),
        // Top-level exclusion
        coded("_valueConstraints.exclude must be a non-empty array; omit it to exclude nothing",
            rules -> rules.putArray("exclude")),
        coded("_valueConstraints.exclude must be a non-empty array; omit it to exclude nothing",
            rules -> rules.put("exclude", "DOID_4")),
        coded("_valueConstraints.exclude[0] is missing 'type'",
            rules -> rules.putArray("exclude").addObject().put("termIri", DOID_4)),
        coded("unsupported coded entry type 'valueSet' at _valueConstraints.exclude[0]",
            rules -> rules.putArray("exclude").addObject().put("type", "valueSet")),
        // Intersections
        coded("_valueConstraints.values[3].of must be an array of at least two operands",
            rules -> values(rules).add(intersection(classOperand()))),
        coded("_valueConstraints.values[3].of must be an array of at least two operands",
            rules -> values(rules).addObject().put("type", "intersection").put("of", "CL")),
        coded("_valueConstraints.values[3] must state only 'type' and 'of', not 'termLabel'",
            rules -> values(rules).add(intersection(classOperand(), ontologyOperand()).put("termLabel", "neuron"))),
        coded("nested intersection at _valueConstraints.values[3].of[1]",
            rules -> values(rules).add(intersection(classOperand(), intersection(classOperand(), ontologyOperand())))),
        coded("unsupported coded entry type 'valueSet' at _valueConstraints.exclude[0].of[0]",
            rules -> rules.putArray("exclude").add(intersection(obj().put("type", "valueSet"), classOperand()))),
        // References
        coded("_valueConstraints.values[1] must state only 'type', 'id' and 'version', not 'resolved'",
            rules -> values(rules).set(1, reference(VC_NEXT_ID, "1.0.0").set("resolved", obj()))),
        coded("_valueConstraints.values[1].id must be a value-constraint IRI",
            rules -> values(rules).set(1, reference(FIELD_ID, "1.0.0"))),
        coded("_valueConstraints.exclude[0].version must be a non-zero semantic version",
            rules -> rules.putArray("exclude").add(reference(VC_NEXT_ID, "0.0.0"))),
        coded("_valueConstraints.values[3].of[1].version must be a non-zero semantic version",
            rules -> values(rules).add(intersection(classOperand(), reference(VC_NEXT_ID, "latest")))),
        coded("_valueConstraints.exclude applies only to a coded value constraint, whose datatype is 'iri'",
            rules -> rules.put("datatype", "xsd:string").putArray("exclude").add(classOperand())),
        coded("_valueConstraints.values[0].version string must be 'latest'", rules -> item(rules, 0).put("version", "v2026")),
        coded("_valueConstraints.values[0].version must be 'latest' or a release pin object",
            rules -> item(rules, 0).put("version", 2026)),
        coded("_valueConstraints.values[0].version.id must identify a release",
            rules -> pin(rules, 0).put("id", "A".repeat(64))),
        coded("_valueConstraints.values[0].version.id must identify a release", rules -> pin(rules, 0).remove("id")),
        coded("_valueConstraints.values[0].version.effectiveDate must be an ISO 8601 date string",
            rules -> pin(rules, 0).put("effectiveDate", 20260701)),
        coded("_valueConstraints.values[0].version.declaredVersion must be a non-blank string",
            rules -> pin(rules, 0).put("declaredVersion", "  ")),
        coded("_valueConstraints.values[0].version.declaredVersion must be a non-blank string",
            rules -> pin(rules, 0).put("declaredVersion", 2026)),
        coded("_valueConstraints.values[0].version must pin a release: a published value constraint cannot use a "
            + "floating branch source", rules -> item(rules, 0).putNull("version")),
        coded("_valueConstraints.values[2].version must pin a release: a published value constraint cannot use a "
            + "floating ontology source", rules -> item(rules, 2).put("version", "latest")),
        // Release pins inside intersections and exclusions
        coded("_valueConstraints.values[3].of[1].version must pin a release: a published value constraint cannot use "
            + "a floating ontology source",
            rules -> values(rules).add(intersection(classOperand(), ontologyOperand().put("version", "latest")))),
        coded("_valueConstraints.values[3].of[0].version must pin a release: a published value constraint cannot use "
            + "a floating branch source",
            rules -> values(rules).add(intersection(branchOperand().without("version"), classOperand()))),
        coded("_valueConstraints.exclude[0].version must pin a release: a published value constraint cannot use a "
            + "floating ontology source", rules -> rules.putArray("exclude").add(ontologyOperand().without("version"))),
        coded("_valueConstraints.exclude[0].of[1].version.id must identify a release",
            rules -> rules.putArray("exclude").add(intersection(classOperand(),
                ontologyOperand().set("version", releasePin("B", "2026-06-01"))))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("corruptDefinitions")
  void refusesCorruptDefinition(String expected, boolean coded, BiConsumer<ObjectNode, ObjectNode> corruption)
      throws IOException {
    ObjectNode node = node(VC_ID, "1.0.0", PUBLISHED, null);
    ObjectNode doc = coded ? codedDoc(VC_ID, PUBLISHED) : stringDoc(VC_ID, "1.0.0", PUBLISHED, null);
    corruption.accept(node, doc);
    Path archive = archive("vc.zip", node, doc);

    assertRefused(ValueConstraintImportValidator.validateResourceArchives(List.of(archive)), archive, expected);
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Valid controls: these prove the corruptions above are refused for the stated reason only

  static Stream<Arguments> validDefinitions() {
    return Stream.of(
        string("string definition as exported", (n, d) -> { }),
        coded("coded definition as exported, with an unpinned class item", rules -> { }),
        string("URN agent and offset timestamp", (n, d) -> d
            .put(ModelNodeNames.PAV_CREATED_BY, "urn:uuid:80000000-0000-4000-8000-000000000001")
            .put(ModelNodeNames.PAV_LAST_UPDATED_ON, "2026-07-01T09:30:00Z")),
        string("explicit null previous version", (n, d) -> {
          d.putNull("pav:previousVersion");
          n.putNull("pav:previousVersion");
        }),
        coded("release pin without optional dates", rules -> pin(rules, 0).without(List.of("effectiveDate",
            "declaredVersion"))),
        coded("composed definition with a pinned intersection and a top-level exclusion", rules -> {
          values(rules).add(intersection(branchOperand(), ontologyOperand()));
          rules.putArray("exclude").add(classOperand()).add(intersection(ontologyOperand(), classOperand()));
        }));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("validDefinitions")
  void acceptsWellFormedDefinitionWithoutIncomingArcs(String label, boolean coded,
                                                      BiConsumer<ObjectNode, ObjectNode> change) throws IOException {
    ObjectNode node = node(VC_ID, "1.0.0", PUBLISHED, null);
    ObjectNode doc = coded ? codedDoc(VC_ID, PUBLISHED) : stringDoc(VC_ID, "1.0.0", PUBLISHED, null);
    change.accept(node, doc);
    Path archive = zip("vc.zip", entries(write(node), write(doc), null));

    ValidationResult result = ValueConstraintImportValidator.validateResourceArchives(List.of(archive));

    assertTrue(result.isValid(), () -> label + ": " + result.errors());
    assertEquals(1, result.valueConstraintCount());
    assertEquals(List.of(archive), result.restoreOrder());
    assertEquals(Optional.empty(), result.predecessorForIndexCheck());
  }

  @Test
  void acceptsADraftDefinitionWithFloatingOntologyAndBranch() throws IOException {
    ObjectNode doc = codedDoc(VC_ID, DRAFT);
    item(rules(doc), 2).put("version", "latest");
    item(rules(doc), 0).remove("version");
    values(rules(doc)).add(intersection(branchOperand().without("version"), ontologyOperand().put("version", "latest")));
    rules(doc).putArray("exclude").add(ontologyOperand().without("version"));
    Path archive = archive("vc-draft.zip", node(VC_ID, "1.0.0", DRAFT, null), doc);

    ValidationResult result = ValueConstraintImportValidator.validateResourceArchives(List.of(archive));

    assertTrue(result.isValid(), () -> "" + result.errors());
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Identity and revision linkage across archives

  @Test
  void acceptsATextualGraphNodePredecessorAndReportsItForTheIndexCheck() throws IOException {
    Path predecessor = archive("vc-1.zip", node(VC_ID, "1.0.0", PUBLISHED, null),
        stringDoc(VC_ID, "1.0.0", PUBLISHED, null));
    ObjectNode successorNode = node(VC_NEXT_ID, "1.1.0", DRAFT, null).put("pav:previousVersion", VC_ID);
    Path successor = archive("vc-2.zip", successorNode, stringDoc(VC_NEXT_ID, "1.1.0", DRAFT, VC_ID));

    ValidationResult result = ValueConstraintImportValidator.validateResourceArchives(List.of(successor, predecessor));

    assertTrue(result.isValid(), () -> "" + result.errors());
    assertEquals(List.of(predecessor, successor), result.restoreOrder());
    assertEquals(Optional.of(VC_ID), result.predecessorForIndexCheck());
  }

  @Test
  void refusesAPredecessorThatIsNotInTheImport() throws IOException {
    Path successor = archive("vc-2.zip", node(VC_NEXT_ID, "1.1.0", DRAFT, VC_ABSENT_ID),
        stringDoc(VC_NEXT_ID, "1.1.0", DRAFT, VC_ABSENT_ID));

    assertRefused(ValueConstraintImportValidator.validateResourceArchives(List.of(successor)), successor,
        "missing previousVersion value constraint dependency '" + VC_ABSENT_ID + "'");
  }

  @Test
  void refusesASelfReferencingRevisionWithoutLoopingOverTheRestoreOrder() throws IOException {
    Path archive = archive("vc-self.zip", node(VC_ID, "1.0.0", PUBLISHED, VC_ID),
        stringDoc(VC_ID, "1.0.0", PUBLISHED, VC_ID));

    assertRefused(ValueConstraintImportValidator.validateResourceArchives(List.of(archive)), archive,
        "cycle detected in value constraint pav:previousVersion chain at '" + VC_ID + "'");
  }

  @Test
  void refusesASuccessorWhoseVersionEqualsItsPredecessor() throws IOException {
    Path predecessor = archive("vc-1.zip", node(VC_ID, "1.0.0", PUBLISHED, null),
        stringDoc(VC_ID, "1.0.0", PUBLISHED, null));
    Path successor = archive("vc-2.zip", node(VC_NEXT_ID, "1.0.0", DRAFT, VC_ID),
        stringDoc(VC_NEXT_ID, "1.0.0", DRAFT, VC_ID));

    assertRefused(ValueConstraintImportValidator.validateResourceArchives(List.of(predecessor, successor)), successor,
        "version '1.0.0' does not follow version '1.0.0' of its pav:previousVersion '" + VC_ID + "'");
  }

  @Test
  void refusesTwoArchivesThatClaimTheSameValueConstraintId() throws IOException {
    Path first = archive("vc-a.zip", node(VC_ID, "1.0.0", PUBLISHED, null), stringDoc(VC_ID, "1.0.0", PUBLISHED, null));
    Path second = archive("vc-b.zip", node(VC_ID, "1.0.0", PUBLISHED, null), stringDoc(VC_ID, "1.0.0", PUBLISHED, null));

    ValidationResult result = ValueConstraintImportValidator.validateResourceArchives(List.of(first, second));

    assertRefused(result, second, "duplicate value constraint @id '" + VC_ID + "' (also in " + first + ")");
    assertEquals(2, result.valueConstraintCount());
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Malformed bindings in fields and elements

  static Stream<Arguments> malformedBindings() {
    String atRoot = " at / ";
    ObjectNode nested = element("1.6.0");
    ((ObjectNode) nested.get(ModelNodeNames.JSON_SCHEMA_PROPERTIES)).putObject("a/b")
        .set(ModelNodeNames.JSON_SCHEMA_ITEMS, boundField(ref(VC_ABSENT_ID, "1.0.0")));
    ObjectNode metadataOnly = element("1.7.0");
    ((ObjectNode) metadataOnly.get(ModelNodeNames.JSON_SCHEMA_PROPERTIES))
        .set(ModelNodeNames.JSON_LD_ID, boundField(ref(VC_ID, "1.0.0")));
    ObjectNode unboundNested = element("1.6.0");
    ((ObjectNode) unboundNested.get(ModelNodeNames.JSON_SCHEMA_PROPERTIES)).putObject("a/b")
        .set(ModelNodeNames.JSON_SCHEMA_ITEMS, unboundField().set(ModelNodeNames.VALUE_CONSTRAINTS,
            obj().set("exclude", obj().arrayNode().add(classOperand()))));
    ObjectNode unversioned = element("1.6.0");
    ((ObjectNode) unversioned.get(ModelNodeNames.JSON_SCHEMA_PROPERTIES)).set("child", boundField(ref(VC_ID, "1.0.0")));
    return Stream.of(
        Arguments.of("_valueConstraintRef" + atRoot + "must be an object with exact id and version", "field",
            boundField(JsonMapper.STRICT_MAPPER.getNodeFactory().textNode(VC_ID))),
        Arguments.of("_valueConstraintRef" + atRoot + "must contain exactly 'id' and 'version'", "field",
            boundField(obj().put("id", VC_ID))),
        Arguments.of("_valueConstraintRef.id" + atRoot + "must be a value-constraint IRI", "field",
            boundField(ref(FIELD_ID, "1.0.0"))),
        Arguments.of("_valueConstraintRef.id" + atRoot + "must be a value-constraint IRI", "field",
            boundField(obj().put("id", 7).put("version", "1.0.0"))),
        Arguments.of("_valueConstraintRef.version" + atRoot + "must be a non-zero semantic version", "field",
            boundField(ref(VC_ID, "0.0.0"))),
        Arguments.of("_valueConstraintRef.version" + atRoot + "must be a non-zero semantic version", "field",
            boundField(ref(VC_ID, "1.0.3000000000"))),
        Arguments.of("_valueConstraintRef.version" + atRoot + "must be a non-zero semantic version", "field",
            boundField(ref(VC_ID, "1.0.12345678901"))),
        Arguments.of("references version '1.0.2147483647' of '" + VC_ID + "', but import holds version '1.0.0'", "field",
            boundField(ref(VC_ID, "1.0.2147483647"))),
        Arguments.of("schema with value-constraint binding at / requires schema:schemaVersion '1.7.0'", "field",
            boundField(ref(VC_ID, "1.0.0")).put("schema:schemaVersion", "1.6.0")),
        Arguments.of("unbound field at / must not carry '_valueConstraints.values'", "field",
            unboundField().set(ModelNodeNames.VALUE_CONSTRAINTS, obj().set("values", obj().arrayNode()))),
        Arguments.of("unbound field at / must not carry '_valueConstraints.exclude'", "field",
            unboundField().set(ModelNodeNames.VALUE_CONSTRAINTS, obj().set("exclude", obj().arrayNode()))),
        Arguments.of("unbound field at /properties/a~1b/items must not carry '_valueConstraints.exclude'", "element",
            unboundNested),
        Arguments.of("bound field at /properties/a~1b/items references missing value constraint '" + VC_ABSENT_ID + "'",
            "element", nested),
        Arguments.of("unbound schema at / must not declare schema:schemaVersion '1.7.0'", "element", metadataOnly),
        Arguments.of("schema with value-constraint binding at / requires schema:schemaVersion '1.7.0'", "element",
            unversioned));
  }

  @ParameterizedTest(name = "{1}: {0}")
  @MethodSource("malformedBindings")
  void refusesMalformedBinding(String expected, String resourceType, ObjectNode schema) throws IOException {
    Path definition = archive("vc.zip", node(VC_ID, "1.0.0", PUBLISHED, null), stringDoc(VC_ID, "1.0.0", PUBLISHED, null));
    ObjectNode schemaNode = obj().put("@id", FIELD_ID).put("resourceType", resourceType);
    Path archive = archive("schema.zip", schemaNode, schema);

    assertRefused(ValueConstraintImportValidator.validateResourceArchives(List.of(definition, archive)), archive,
        expected);
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Assertions and fixtures

  private static void assertRefused(ValidationResult result, Path archive, String expected) {
    assertFalse(result.isValid(), "expected a refusal: " + expected);
    assertTrue(result.errors().stream().anyMatch(e -> e.startsWith(archive + ": ") && e.contains(expected)),
        () -> "expected '" + expected + "' for " + archive.getFileName() + " in " + result.errors());
    assertTrue(result.restoreOrder().isEmpty(), "a refused import has no restore order");
  }

  private static Arguments string(String expected, BiConsumer<ObjectNode, ObjectNode> change) {
    return Arguments.of(expected, false, change);
  }

  private static Arguments coded(String expected, Consumer<ObjectNode> rulesChange) {
    return Arguments.of(expected, true, (BiConsumer<ObjectNode, ObjectNode>) (n, d) -> rulesChange.accept(rules(d)));
  }

  private static ObjectNode rules(ObjectNode doc) {
    return (ObjectNode) doc.get(ModelNodeNames.VALUE_CONSTRAINTS);
  }

  private static ArrayNode values(ObjectNode rules) {
    return (ArrayNode) rules.get("values");
  }

  private static ObjectNode item(ObjectNode rules, int index) {
    return (ObjectNode) values(rules).get(index);
  }

  private static ObjectNode pin(ObjectNode rules, int index) {
    return (ObjectNode) item(rules, index).get("version");
  }

  /** Converts single quotes to double quotes so JSON fixtures stay readable. */
  private static String q(String json) {
    return json.replace('\'', '"');
  }

  private static Map<String, String> entries(String node, String content, String arcs) {
    Map<String, String> entries = new LinkedHashMap<>();
    entries.put("readme.txt", "an unrelated entry keeps the ZIP non-empty");
    if (node != null) {
      entries.put(ImportExportConstants.NODE_SUFFIX, node);
    }
    if (content != null) {
      entries.put(ImportExportConstants.CONTENT_SUFFIX, content);
    }
    if (arcs != null) {
      entries.put(ImportExportConstants.INCOMING_SUFFIX, arcs);
    }
    return entries;
  }

  private Path zip(String name, Map<String, String> entries) throws IOException {
    Path path = tempDir.resolve(name);
    try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(path))) {
      for (Map.Entry<String, String> e : entries.entrySet()) {
        out.putNextEntry(new ZipEntry(e.getKey()));
        out.write(e.getValue().getBytes(StandardCharsets.UTF_8));
        out.closeEntry();
      }
    }
    return path;
  }

  /** Writes an archive with an empty array of incoming arcs. */
  private Path archive(String name, JsonNode node, JsonNode content) throws IOException {
    return zip(name, entries(write(node), write(content), "[]"));
  }

  private static String write(JsonNode json) throws IOException {
    return JsonMapper.STRICT_MAPPER.writeValueAsString(json);
  }

  private static ObjectNode obj() {
    return JsonMapper.STRICT_MAPPER.createObjectNode();
  }

  private static ObjectNode node(String id, String version, String status, String previousVersion) {
    ObjectNode n = obj().put("@id", id).put("resourceType", "value-constraint")
        .put("pav:version", version).put("bibo:status", status);
    if (previousVersion != null) {
      n.putObject("pav:previousVersion").put("id", previousVersion);
    }
    return n;
  }

  private static ObjectNode ref(String id, String version) {
    return obj().put("id", id).put("version", version);
  }

  private static ObjectNode boundField(JsonNode ref) {
    ObjectNode field = unboundField().put("schema:schemaVersion", "1.7.0");
    field.set(ModelNodeNames.VALUE_CONSTRAINT_REF, ref);
    return field;
  }

  private static ObjectNode unboundField() {
    return obj().put("@type", CedarResourceType.AtType.FIELD).put("schema:schemaVersion", "1.6.0");
  }

  private static ObjectNode element(String schemaVersion) {
    ObjectNode element = obj().put("@type", ModelNodeNames.ELEMENT_SCHEMA_ARTIFACT_TYPE_IRI)
        .put("schema:schemaVersion", schemaVersion);
    element.putObject(ModelNodeNames.JSON_SCHEMA_PROPERTIES);
    return element;
  }

  private static ObjectNode envelope(String id, String name, String version, String status) {
    ObjectNode doc = obj().put("@id", id).put("@type", CedarResourceType.AtType.VALUE_CONSTRAINT);
    doc.set("@context", SchemaContexts.field());
    return doc.put("schema:name", name).put("schema:schemaVersion", "1.7.0")
        .put("pav:version", version).put("bibo:status", status);
  }

  private static ObjectNode stringDoc(String id, String version, String status, String previousVersion) {
    ObjectNode doc = envelope(id, "Specimen identifier", version, status);
    if (previousVersion != null) {
      doc.put("pav:previousVersion", previousVersion);
    }
    doc.putObject(ModelNodeNames.VALUE_CONSTRAINTS)
        .put("datatype", "xsd:string").put("minLength", 6).put("maxLength", 16).put("regex", "^SP-[A-Z0-9]+$");
    return doc;
  }

  /** A flat coded definition: a pinned branch, an unpinned class and a pinned ontology, in that order. */
  private static ObjectNode codedDoc(String id, String status) {
    ObjectNode doc = envelope(id, "Epithelial cell types", "1.0.0", status);
    ObjectNode rules = doc.putObject(ModelNodeNames.VALUE_CONSTRAINTS).put("datatype", "iri");
    rules.putArray("values").add(branchOperand()).add(classOperand()).add(ontologyOperand());
    return doc;
  }

  private static ObjectNode branchOperand() {
    ObjectNode branch = obj().put("type", "branch").put("sourceAcronym", "CL").put("sourceName", "Cell Ontology")
        .put("sourceSystem", "bioportal").put("termBaseIri", "http://purl.obolibrary.org/obo/CL_0000066")
        .put("termBaseLabel", "epithelial cell").put("termMaxDepth", 0);
    branch.set("version", releasePin("a", "2026-07-01"));
    return branch;
  }

  private static ObjectNode classOperand() {
    return obj().put("type", "class").put("sourceAcronym", "CL")
        .put("termIri", "http://purl.obolibrary.org/obo/CL_0000540").put("termType", "class").put("termLabel", "neuron");
  }

  private static ObjectNode ontologyOperand() {
    ObjectNode ontology = obj().put("type", "ontology").put("sourceAcronym", "DOID")
        .put("sourceName", "Human Disease Ontology").put("sourceUri", "https://data.bioontology.org/ontologies/DOID");
    ontology.set("version", releasePin("b", "2026-06-01"));
    return ontology;
  }

  private static ObjectNode intersection(ObjectNode... operands) {
    ObjectNode intersection = obj().put("type", "intersection");
    ArrayNode of = intersection.putArray("of");
    for (ObjectNode operand : operands) {
      of.add(operand);
    }
    return intersection;
  }

  private static ObjectNode reference(String id, String version) {
    return obj().put("type", "reference").put("id", id).put("version", version);
  }

  private static ObjectNode releasePin(String hexDigit, String date) {
    return obj().put("id", hexDigit.repeat(64)).put("effectiveDate", date).put("declaredVersion", date);
  }
}
