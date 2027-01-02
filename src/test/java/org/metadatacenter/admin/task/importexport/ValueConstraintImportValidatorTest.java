package org.metadatacenter.admin.task.importexport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import org.metadatacenter.admin.SchemaContexts;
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
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ValueConstraintImportValidatorTest {

  private static final String VC_STRING_ID = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001";
  private static final String VC_STRING_V2_ID = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000011";
  private static final String VC_NUMERIC_ID = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000002";
  private static final String VC_CODED_ID = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000003";
  private static final String VC_APPROVED_ID = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000004";
  private static final String VC_WITHDRAWN_ID = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000005";
  private static final String VC_COMPOSED_ID = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000010";
  private static final String VC_CHAIN_ID = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000012";
  private static final String PUBLISHED = BiboStatus.PUBLISHED.getValue();
  private static final String DRAFT = BiboStatus.DRAFT.getValue();
  private static final String FIELD_ID = "https://repo.metadatacenter.org/template-fields/20000000-0000-4000-8000-000000000001";
  private static final String TEMPLATE_ID = "https://repo.metadatacenter.org/templates/30000000-0000-4000-8000-000000000001";
  private static final String FOLDER_ID = "https://repo.metadatacenter.org/folders/40000000-0000-4000-8000-000000000001";
  private static final String USER_ID = "https://metadatacenter.org/users/50000000-0000-4000-8000-000000000001";

  @TempDir
  Path tempDir;

  @Test
  void acceptsLegacyFourFamilyArchiveWithoutValueConstraints() throws Exception {
    Path folder = writeArchive("folder.zip", node(FOLDER_ID, "folder", null, null, null), null, arcs());
    ObjectNode legacyField = JsonMapper.STRICT_MAPPER.createObjectNode();
    legacyField.put("@id", FIELD_ID);
    legacyField.put("@type", CedarResourceType.AtType.FIELD);
    legacyField.put("schema:name", "Legacy Inline Field");
    legacyField.put("schema:schemaVersion", "1.6.0");
    legacyField.putObject("_ui").put("inputType", "textfield");
    ObjectNode vc = legacyField.putObject("_valueConstraints");
    vc.put("requiredValue", false);
    vc.put("minLength", 2);
    Path field = writeArchive("field.zip", node(FIELD_ID, "field", "1.0.0", "bibo:draft", null), legacyField,
        arcs(arc(FOLDER_ID, FIELD_ID, "CONTAINS"), arc(USER_ID, FIELD_ID, "OWNS")));

    var result = ValueConstraintImportValidator.validateResourceArchives(List.of(folder, field));

    assertTrue(result.isValid(), () -> "unexpected errors: " + result.errors());
    assertEquals(1, result.resourceCounts().get(CedarResourceType.FOLDER));
    assertEquals(1, result.resourceCounts().get(CedarResourceType.FIELD));
    assertEquals(0, result.valueConstraintCount());
    assertEquals(0, result.boundFieldCount());
  }

  @Test
  void acceptsValidStandaloneValueConstraintsAndBoundFieldsIncludingNestedAndRepeated() throws Exception {
    ObjectNode strVcDoc = standaloneStringDoc(VC_STRING_ID, "1.2.2", BiboStatus.PUBLISHED.getValue(), null);
    Path strVc = writeArchive("vc-str.zip",
        node(VC_STRING_ID, "value-constraint", "1.2.2", BiboStatus.PUBLISHED.getValue(), null), strVcDoc,
        arcs(arc(FOLDER_ID, VC_STRING_ID, "CONTAINS"), arc(USER_ID, VC_STRING_ID, "VIEWER_ROLE")));

    ObjectNode strVcV2Doc = standaloneStringDoc(VC_STRING_V2_ID, "1.3.0", BiboStatus.DRAFT.getValue(), VC_STRING_ID);
    Path strVcV2 = writeArchive("vc-str-v2.zip",
        node(VC_STRING_V2_ID, "value-constraint", "1.3.0", BiboStatus.DRAFT.getValue(), VC_STRING_ID), strVcV2Doc,
        arcs(arc(VC_STRING_V2_ID, VC_STRING_ID, "PREVIOUSVERSION")));

    ObjectNode numVcDoc = standaloneNumericDoc(VC_NUMERIC_ID, "1.3.3", BiboStatus.PUBLISHED.getValue());
    Path numVc = writeArchive("vc-num.zip",
        node(VC_NUMERIC_ID, "value-constraint", "1.3.3", BiboStatus.PUBLISHED.getValue(), null), numVcDoc, arcs());

    ObjectNode codedVcDoc = standaloneCodedDoc(VC_CODED_ID, "1.0.0", BiboStatus.PUBLISHED.getValue());
    Path codedVc = writeArchive("vc-coded.zip",
        node(VC_CODED_ID, "value-constraint", "1.0.0", BiboStatus.PUBLISHED.getValue(), null), codedVcDoc, arcs());

    Path boundField = writeArchive("bound-field.zip",
        node(FIELD_ID, "field", "1.0.0", BiboStatus.DRAFT.getValue(), null),
        boundTextFieldDoc(FIELD_ID, VC_STRING_ID, "1.2.2"), arcs());

    var definitions = Map.of(VC_STRING_ID, strVcDoc, VC_NUMERIC_ID, numVcDoc, VC_CODED_ID, codedVcDoc);
    String yaml = """
        type: template
        name: Specimens
        children:
          - key: specimenId
            type: text-field
            name: Specimen identifier
            constraint: {id: "%s", version: 1.2.2}
            configuration:
              propertyIri: https://example.org/properties/specimenId
          - key: viability
            type: numeric-field
            name: Viability
            constraint: {id: "%s", version: 1.3.3}
            configuration:
              propertyIri: https://example.org/properties/viability
              multiple: true
          - key: cellElement
            type: element
            name: Cell
            configuration:
              propertyIri: https://example.org/properties/cellElement
            children:
              - key: cellType
                type: controlled-term-field
                name: Cell type
                constraint: {id: "%s", version: 1.0.0}
                configuration:
                  propertyIri: https://example.org/properties/cellType
        """.formatted(VC_STRING_ID, VC_NUMERIC_ID, VC_CODED_ID);
    ObjectNode template = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(
        org.metadatacenter.util.artifact.ArtifactYamlTranscoder.yamlToJsonString(yaml, CedarResourceType.TEMPLATE, null,
            id -> java.util.Optional.of(new org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader()
                .readValueConstraintArtifact(definitions.get(id.toString()))), null));
    template.put("@id", TEMPLATE_ID);
    Path templateArchive = writeArchive("template.zip",
        node(TEMPLATE_ID, "template", "1.0.0", BiboStatus.DRAFT.getValue(), null), template, arcs());

    var result = ValueConstraintImportValidator.validateResourceArchives(
        List.of(strVc, strVcV2, numVc, codedVc, boundField, templateArchive));

    assertTrue(result.isValid(), () -> "unexpected errors: " + result.errors());
    assertEquals(4, result.valueConstraintCount());
    assertEquals(4, result.boundFieldCount());
  }

  @Test
  void refusesBoundFieldWithMissingDraftOrWrongVersionDependency() throws Exception {
    ObjectNode draftVcDoc = standaloneStringDoc(VC_STRING_ID, "0.0.1", BiboStatus.DRAFT.getValue(), null);
    Path draftVc = writeArchive("vc-draft.zip",
        node(VC_STRING_ID, "value-constraint", "0.0.1", BiboStatus.DRAFT.getValue(), null), draftVcDoc, arcs());

    ObjectNode pubNumDoc = standaloneNumericDoc(VC_NUMERIC_ID, "2.0.0", BiboStatus.PUBLISHED.getValue());
    Path pubNum = writeArchive("vc-num.zip",
        node(VC_NUMERIC_ID, "value-constraint", "2.0.0", BiboStatus.PUBLISHED.getValue(), null), pubNumDoc, arcs());

    Path missingRefField = writeArchive("missing-ref.zip",
        node(FIELD_ID, "field", "1.0.0", BiboStatus.DRAFT.getValue(), null),
        boundTextFieldDoc(FIELD_ID, VC_CODED_ID, "1.0.0"), arcs());
    Path draftRefField = writeArchive("draft-ref.zip",
        node(FIELD_ID + "a", "field", "1.0.0", BiboStatus.DRAFT.getValue(), null),
        boundTextFieldDoc(FIELD_ID + "a", VC_STRING_ID, "0.0.1"), arcs());
    Path wrongVersionField = writeArchive("wrong-ver.zip",
        node(FIELD_ID + "b", "field", "1.0.0", BiboStatus.DRAFT.getValue(), null),
        boundNumericFieldDoc(VC_NUMERIC_ID, "1.3.3"), arcs());

    var result = ValueConstraintImportValidator.validateResourceArchives(
        List.of(draftVc, pubNum, missingRefField, draftRefField, wrongVersionField));

    assertFalse(result.isValid());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("missing value constraint")), () -> "" + result.errors());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("non-published value constraint")), () -> "" + result.errors());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("but import holds version '2.0.0'")), () -> "" + result.errors());
  }

  @Test
  void aNewPublishedOntologyPinCannotReplaceTheOneOnAnOlderBoundField() throws Exception {
    String status = BiboStatus.PUBLISHED.getValue();
    String nextId = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000099";
    Path original = writeArchive("original.zip", node(VC_CODED_ID, "value-constraint", "1.0.0", status, null),
        standaloneCodedDoc(VC_CODED_ID, "1.0.0", status), arcs());
    ObjectNode next = standaloneCodedDoc(nextId, "2.0.0", status);
    next.put("pav:previousVersion", VC_CODED_ID);
    String newPin = "c".repeat(64);
    ((ObjectNode) next.at("/_valueConstraints/values/2/version")).put("id", newPin);
    Path successor = writeArchive("next.zip", node(nextId, "value-constraint", "2.0.0", status, VC_CODED_ID),
        next, arcs());
    ObjectNode field = boundCodedFieldDoc(VC_CODED_ID, "1.0.0");
    ObjectNode graph = node(FIELD_ID, "field", "1.0.0", BiboStatus.DRAFT.getValue(), null);
    Path pinned = writeArchive("pinned.zip", graph, field, arcs());
    var valid = ValueConstraintImportValidator.validateResourceArchives(List.of(successor, pinned, original));
    assertTrue(valid.isValid(), () -> "" + valid.errors());
    assertEquals(2, valid.valueConstraintCount());
    assertEquals(1, valid.boundFieldCount());

    ((ObjectNode) field.at("/_valueConstraints/ontologies/0/version")).put("id", newPin);
    Path drifted = writeArchive("drifted.zip", graph, field, arcs());
    var refused = ValueConstraintImportValidator.validateResourceArchives(List.of(original, successor, drifted));
    assertTrue(refused.errors().stream().anyMatch(e -> e.contains("bound controlled-term field effective rules")),
        () -> "" + refused.errors());
  }

  @Test
  void refusesTamperedEffectiveRulesAndIncompatibleFieldKinds() throws Exception {
    Path strVc = writeArchive("vc-str.zip",
        node(VC_STRING_ID, "value-constraint", "1.2.2", BiboStatus.PUBLISHED.getValue(), null),
        standaloneStringDoc(VC_STRING_ID, "1.2.2", BiboStatus.PUBLISHED.getValue(), null), arcs());
    Path numVc = writeArchive("vc-num.zip",
        node(VC_NUMERIC_ID, "value-constraint", "1.3.3", BiboStatus.PUBLISHED.getValue(), null),
        standaloneNumericDoc(VC_NUMERIC_ID, "1.3.3", BiboStatus.PUBLISHED.getValue()), arcs());
    Path codedVc = writeArchive("vc-coded.zip",
        node(VC_CODED_ID, "value-constraint", "1.0.0", BiboStatus.PUBLISHED.getValue(), null),
        standaloneCodedDoc(VC_CODED_ID, "1.0.0", BiboStatus.PUBLISHED.getValue()), arcs());

    // These controls must pass before changing the rules. Otherwise a malformed test envelope
    // could make the tampering cases pass for an unrelated reason.
    for (ObjectNode control : List.of(boundTextFieldDoc(FIELD_ID, VC_STRING_ID, "1.2.2"),
        boundNumericFieldDoc(VC_NUMERIC_ID, "1.3.3"), boundCodedFieldDoc(VC_CODED_ID, "1.0.0"))) {
      Path good = writeArchive("control.zip", node(FIELD_ID, "field", "1.0.0", BiboStatus.DRAFT.getValue(), null),
          control, arcs());
      var checked = ValueConstraintImportValidator.validateResourceArchives(List.of(strVc, numVc, codedVc, good));
      assertTrue(checked.isValid(), () -> "" + checked.errors());
    }
    ObjectNode tamperedText = boundTextFieldDoc(FIELD_ID, VC_STRING_ID, "1.2.2");
    ((ObjectNode) tamperedText.get("_valueConstraints")).put("minLength", 1);
    Path tamperedTextArchive = writeArchive("tampered-text.zip",
        node(FIELD_ID, "field", "1.0.0", BiboStatus.DRAFT.getValue(), null), tamperedText, arcs());

    ObjectNode tamperedNum = boundNumericFieldDoc(VC_NUMERIC_ID, "1.3.3");
    ((ObjectNode) tamperedNum.get("_valueConstraints")).put("maxValue", 999);
    Path tamperedNumArchive = writeArchive("tampered-num.zip",
        node(FIELD_ID + "2", "field", "1.0.0", BiboStatus.DRAFT.getValue(), null), tamperedNum, arcs());

    ObjectNode tamperedCoded = boundCodedFieldDoc(VC_CODED_ID, "1.0.0");
    ((ArrayNode) tamperedCoded.get("_valueConstraints").get("branches")).removeAll();
    Path tamperedCodedArchive = writeArchive("tampered-coded.zip",
        node(FIELD_ID + "3", "field", "1.0.0", BiboStatus.DRAFT.getValue(), null), tamperedCoded, arcs());

    // Wrong field kind: numeric constraint bound to a text field.
    ObjectNode wrongKind = boundTextFieldDoc(FIELD_ID + "4", VC_NUMERIC_ID, "1.3.3");
    Path wrongKindArchive = writeArchive("wrong-kind.zip",
        node(FIELD_ID + "4", "field", "1.0.0", BiboStatus.DRAFT.getValue(), null), wrongKind, arcs());

    // Wrong schemaVersion: 1.6.0 on a bound field.
    ObjectNode wrongSchemaVersion = boundTextFieldDoc(FIELD_ID + "5", VC_STRING_ID, "1.2.2");
    wrongSchemaVersion.put("schema:schemaVersion", "1.6.0");
    Path wrongSchemaVersionArchive = writeArchive("wrong-sv.zip",
        node(FIELD_ID + "5", "field", "1.0.0", BiboStatus.DRAFT.getValue(), null), wrongSchemaVersion, arcs());

    var result = ValueConstraintImportValidator.validateResourceArchives(List.of(
        strVc, numVc, codedVc, tamperedTextArchive, tamperedNumArchive, tamperedCodedArchive,
        wrongKindArchive, wrongSchemaVersionArchive));

    assertFalse(result.isValid());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("bound text field effective rules")), () -> "" + result.errors());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("bound numeric field effective rules")), () -> "" + result.errors());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("bound controlled-term field effective rules")), () -> "" + result.errors());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("incompatible with numeric value constraint")), () -> "" + result.errors());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("requires schema:schemaVersion '1.7.0'")), () -> "" + result.errors());
  }

  @Test
  void refusesMalformedCompositionAndInvalidStandaloneDefinitions() throws Exception {
    ObjectNode compositeVc = standaloneCodedDoc(VC_CODED_ID, "1.0.0", BiboStatus.DRAFT.getValue());
    ((ObjectNode) compositeVc.get("_valueConstraints")).putArray("exclude");
    ((ArrayNode) compositeVc.get("_valueConstraints").get("values"))
        .addObject().put("type", "intersection").putArray("of");
    Path compositeArchive = writeArchive("vc-comp.zip",
        node(VC_CODED_ID, "value-constraint", "1.0.0", BiboStatus.DRAFT.getValue(), null), compositeVc, arcs());

    ObjectNode badStringVc = standaloneStringDoc(VC_STRING_ID, "0.0.0", BiboStatus.DRAFT.getValue(), null);
    badStringVc.putObject("_ui").put("inputType", "textfield");
    ObjectNode badStrRules = (ObjectNode) badStringVc.get("_valueConstraints");
    badStrRules.put("minLength", 10);
    badStrRules.put("maxLength", 5);
    badStrRules.put("regex", "[unclosed");
    badStrRules.put("requiredValue", true);
    Path badStringArchive = writeArchive("vc-bad-str.zip",
        node(VC_STRING_ID, "value-constraint", "1.0.0", BiboStatus.PUBLISHED.getValue(), null), badStringVc, arcs());

    ObjectNode badNumVc = standaloneNumericDoc(VC_NUMERIC_ID, "1.0.0", BiboStatus.DRAFT.getValue());
    ObjectNode badNumRules = (ObjectNode) badNumVc.get("_valueConstraints");
    badNumRules.put("datatype", "xsd:int");
    badNumRules.put("minValue", 50);
    badNumRules.put("maxValue", 10);
    badNumRules.put("decimalPlaces", 2);
    Path badNumArchive = writeArchive("vc-bad-num.zip",
        node(VC_NUMERIC_ID, "value-constraint", "1.0.0", BiboStatus.DRAFT.getValue(), null), badNumVc, arcs());

    var result = ValueConstraintImportValidator.validateResourceArchives(
        List.of(compositeArchive, badStringArchive, badNumArchive));

    assertFalse(result.isValid());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("_valueConstraints.exclude must be a non-empty array")),
        () -> "" + result.errors());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("_valueConstraints.values[3].of must be an array of at least two operands")),
        () -> "" + result.errors());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("must not contain '_ui'")), () -> "" + result.errors());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("vc-bad-num.zip: invalid standalone definition")),
        () -> "" + result.errors());
  }

  @Test
  void rejectsEachInvalidRuleIndependentlyOfOtherArchiveErrors() throws Exception {
    int i = 0;
    for (ObjectNode invalid : List.of(
        JsonMapper.STRICT_MAPPER.createObjectNode().put("datatype", "xsd:string").put("minLength", 10).put("maxLength", 1),
        JsonMapper.STRICT_MAPPER.createObjectNode().put("datatype", "xsd:string").put("regex", "[unclosed"),
        JsonMapper.STRICT_MAPPER.createObjectNode().put("datatype", "xsd:int").put("decimalPlaces", 2),
        JsonMapper.STRICT_MAPPER.createObjectNode().put("datatype", "xsd:string").put("requiredValue", true))) {
      ObjectNode definition = standaloneStringDoc(VC_STRING_ID, "1.0.0", BiboStatus.DRAFT.getValue(), null);
      definition.set("_valueConstraints", invalid);
      Path file = writeArchive("invalid-rule-" + ++i + ".zip",
          node(VC_STRING_ID, "value-constraint", "1.0.0", BiboStatus.DRAFT.getValue(), null), definition, arcs());
      assertFalse(ValueConstraintImportValidator.validateResourceArchives(List.of(file)).isValid(), invalid::toString);
    }
  }

  @Test
  void refusesMissingDuplicateAndCyclicPredecessorChainsAndUnknownArcLabels() throws Exception {
    ObjectNode vc1 = standaloneStringDoc(VC_STRING_ID, "1.0.0", BiboStatus.PUBLISHED.getValue(), VC_STRING_V2_ID);
    ObjectNode vc2 = standaloneStringDoc(VC_STRING_V2_ID, "1.1.0", BiboStatus.DRAFT.getValue(), VC_STRING_ID);
    String thirdId = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000099";
    ObjectNode vc3 = standaloneStringDoc(thirdId, "1.2.0", BiboStatus.DRAFT.getValue(), VC_STRING_ID);

    Path a1 = writeArchive("vc1.zip", node(VC_STRING_ID, "value-constraint", "1.0.0", BiboStatus.PUBLISHED.getValue(), VC_STRING_V2_ID),
        vc1, arcs(arc(USER_ID, VC_STRING_ID, "UNKNOWN_FUTURE_RELATION")));
    Path a2 = writeArchive("vc2.zip", node(VC_STRING_V2_ID, "value-constraint", "1.1.0", BiboStatus.DRAFT.getValue(), VC_STRING_ID),
        vc2, arcs());
    Path a3 = writeArchive("vc3.zip", node(thirdId, "value-constraint", "1.2.0", BiboStatus.DRAFT.getValue(), VC_STRING_ID),
        vc3, arcs());

    var result = ValueConstraintImportValidator.validateResourceArchives(List.of(a1, a2, a3));

    assertFalse(result.isValid());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("unsupported relation label 'UNKNOWN_FUTURE_RELATION'")),
        () -> "" + result.errors());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("duplicate successor for pav:previousVersion")),
        () -> "" + result.errors());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("cycle detected")),
        () -> "" + result.errors());
  }

  @Test
  void validatesAuxiliaryArchivesAndRejectsCorruptArchives() throws Exception {
    ObjectNode userNode = JsonMapper.STRICT_MAPPER.createObjectNode().put("@id", USER_ID);
    ObjectNode userDoc = JsonMapper.STRICT_MAPPER.createObjectNode().put("@id", USER_ID);
    Path validUser = writeArchive("user-ok.zip", userNode, userDoc, arcs());
    assertNull(ValueConstraintImportValidator.validateAuxiliaryArchive(validUser, true));

    Path badArcUser = writeArchive("user-bad-arc.zip", userNode, userDoc,
        arcs(arc(USER_ID, USER_ID, "NOT_A_LABEL")));
    assertNotNull(ValueConstraintImportValidator.validateAuxiliaryArchive(badArcUser, true));

    Path missingContentUser = writeArchive("user-no-content.zip", userNode, null, arcs());
    assertNotNull(ValueConstraintImportValidator.validateAuxiliaryArchive(missingContentUser, true));
    assertNull(ValueConstraintImportValidator.validateAuxiliaryArchive(missingContentUser, false));

    Path corrupt = tempDir.resolve("corrupt.zip");
    Files.writeString(corrupt, "not a zip");
    assertNotNull(ValueConstraintImportValidator.validateAuxiliaryArchive(corrupt, false));
    var corruptResult = ValueConstraintImportValidator.validateResourceArchives(List.of(corrupt));
    assertFalse(corruptResult.isValid());
    assertTrue(corruptResult.errors().get(0).contains("cannot be read"));
  }

  @Test
  void refusesMalformedValueConstraintRefAndUnbound170Schema() throws Exception {
    ObjectNode malformedRefField = JsonMapper.STRICT_MAPPER.createObjectNode();
    malformedRefField.put("@id", FIELD_ID);
    malformedRefField.put("@type", CedarResourceType.AtType.FIELD);
    malformedRefField.put("schema:schemaVersion", "1.7.0");
    ObjectNode ref = malformedRefField.putObject(ModelNodeNames.VALUE_CONSTRAINT_REF);
    ref.put("id", VC_STRING_ID);
    ref.put("version", "1.0.0");
    ref.put("extra", "not-allowed");
    Path malformed = writeArchive("malformed-ref.zip",
        node(FIELD_ID, "field", "1.0.0", BiboStatus.DRAFT.getValue(), null), malformedRefField, arcs());

    ObjectNode unbound170 = JsonMapper.STRICT_MAPPER.createObjectNode();
    unbound170.put("@id", FIELD_ID + "u");
    unbound170.put("@type", CedarResourceType.AtType.FIELD);
    unbound170.put("schema:schemaVersion", "1.7.0");
    Path unbound = writeArchive("unbound-170.zip",
        node(FIELD_ID + "u", "field", "1.0.0", BiboStatus.DRAFT.getValue(), null), unbound170, arcs());

    var result = ValueConstraintImportValidator.validateResourceArchives(List.of(malformed, unbound));
    assertFalse(result.isValid());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("must contain exactly 'id' and 'version'")),
        () -> "" + result.errors());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("unbound schema")),
        () -> "" + result.errors());
  }

  @Test
  void refusesAPublishedDefinitionWithAFloatingOrMalformedReleasePin() throws Exception {
    ObjectNode floating = standaloneCodedDoc(VC_CODED_ID, "1.0.0", BiboStatus.PUBLISHED.getValue());
    ArrayNode values = (ArrayNode) floating.get("_valueConstraints").get("values");
    ((ObjectNode) values.get(0)).put("version", "latest");
    ((ObjectNode) values.get(2)).putObject("version").put("id", "2026-06").put("effectiveDate", "June 2026");
    Path published = writeArchive("vc-floating.zip",
        node(VC_CODED_ID, "value-constraint", "1.0.0", BiboStatus.PUBLISHED.getValue(), null), floating, arcs());

    var result = ValueConstraintImportValidator.validateResourceArchives(List.of(published));

    assertFalse(result.isValid());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("values[0].version must pin a release")),
        () -> "" + result.errors());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("values[2].version.id must identify a release")),
        () -> "" + result.errors());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("values[2].version.effectiveDate")),
        () -> "" + result.errors());
    assertTrue(result.restoreOrder().isEmpty(), "an invalid import has no restore order");
  }

  @Test
  void acceptsADraftDefinitionWithFloatingSources() throws Exception {
    ObjectNode draft = standaloneCodedDoc(VC_CODED_ID, "1.0.0", BiboStatus.DRAFT.getValue());
    ArrayNode values = (ArrayNode) draft.get("_valueConstraints").get("values");
    ((ObjectNode) values.get(0)).put("version", "latest");
    ((ObjectNode) values.get(2)).remove("version");
    Path archive = writeArchive("vc-draft-floating.zip",
        node(VC_CODED_ID, "value-constraint", "1.0.0", BiboStatus.DRAFT.getValue(), null), draft, arcs());

    var result = ValueConstraintImportValidator.validateResourceArchives(List.of(archive));

    assertTrue(result.isValid(), () -> "unexpected errors: " + result.errors());
  }

  @Test
  void refusesADraftOrNonIncreasingPredecessorAndMalformedProvenance() throws Exception {
    ObjectNode predecessor = standaloneStringDoc(VC_STRING_ID, "1.1.0", BiboStatus.DRAFT.getValue(), null);
    predecessor.put("pav:createdOn", "yesterday");
    predecessor.put("pav:createdBy", "alice");
    ObjectNode successor = standaloneStringDoc(VC_STRING_V2_ID, "1.0.9", BiboStatus.DRAFT.getValue(), VC_STRING_ID);
    Path a1 = writeArchive("vc-pred.zip",
        node(VC_STRING_ID, "value-constraint", "1.1.0", BiboStatus.DRAFT.getValue(), null), predecessor, arcs());
    Path a2 = writeArchive("vc-succ.zip",
        node(VC_STRING_V2_ID, "value-constraint", "1.0.9", BiboStatus.DRAFT.getValue(), VC_STRING_ID), successor,
        arcs());

    var result = ValueConstraintImportValidator.validateResourceArchives(List.of(a1, a2));

    assertFalse(result.isValid());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("is not published (status 'bibo:draft')")),
        () -> "" + result.errors());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("version '1.0.9' does not follow version '1.1.0'")),
        () -> "" + result.errors());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("provenance 'pav:createdOn'")),
        () -> "" + result.errors());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("provenance 'pav:createdBy'")),
        () -> "" + result.errors());
  }

  @Test
  void ordersTheRestoreSoEachRevisionPrecedesItsSuccessorAndItsBoundFields() throws Exception {
    Path folder = writeArchive("folder.zip", node(FOLDER_ID, "folder", null, null, null), null, arcs());
    ObjectNode published = standaloneStringDoc(VC_STRING_ID, "1.2.2", BiboStatus.PUBLISHED.getValue(), null);
    published.put("pav:createdOn", "2026-07-01T09:30:00-07:00");
    published.put("pav:createdBy", USER_ID);
    Path predecessor = writeArchive("vc-pub.zip",
        node(VC_STRING_ID, "value-constraint", "1.2.2", BiboStatus.PUBLISHED.getValue(), null), published, arcs());
    Path successor = writeArchive("vc-draft.zip",
        node(VC_STRING_V2_ID, "value-constraint", "1.3.0", BiboStatus.DRAFT.getValue(), VC_STRING_ID),
        standaloneStringDoc(VC_STRING_V2_ID, "1.3.0", BiboStatus.DRAFT.getValue(), VC_STRING_ID), arcs());
    Path boundField = writeArchive("bound-field.zip",
        node(FIELD_ID, "field", "1.0.0", BiboStatus.DRAFT.getValue(), null),
        boundTextFieldDoc(FIELD_ID, VC_STRING_ID, "1.2.2"), arcs());

    var result = ValueConstraintImportValidator.validateResourceArchives(
        List.of(boundField, successor, predecessor, folder));

    assertTrue(result.isValid(), () -> "unexpected errors: " + result.errors());
    assertEquals(List.of(folder, predecessor, successor, boundField), result.restoreOrder());
  }

  @Test
  void booleanBindingKeepsFalseAndRejectsInconsistentProjections() throws Exception {
    String id = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000044";
    String published = BiboStatus.PUBLISHED.getValue();
    ObjectNode definition = standaloneStringDoc(id, "1.0.0", published, null);
    definition.putObject("_valueConstraints").put("datatype", "xsd:boolean");
    Path domain = writeArchive("domain.zip", node(id, "value-constraint", "1.0.0", published, null), definition, arcs());
    String yaml = """
        type: boolean-field
        name: Frozen
        constraint: {id: "%s", version: 1.0.0}
        default: false
        """.formatted(id);
    ObjectNode field = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(
        org.metadatacenter.util.artifact.ArtifactYamlTranscoder.yamlToJsonString(yaml, CedarResourceType.FIELD, null,
            ref -> java.util.Optional.of(new org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader()
                .readValueConstraintArtifact(definition)), null));
    field.put("@id", FIELD_ID);
    ObjectNode envelope = node(FIELD_ID, "field", "1.0.0", BiboStatus.DRAFT.getValue(), null);
    JsonNode value = field.at("/_valueConstraints/defaultValue");
    assertTrue(value.isBoolean() && !value.booleanValue());
    Path direct = writeArchive("boolean.zip", envelope, field, arcs());
    var result = ValueConstraintImportValidator.validateResourceArchives(List.of(direct, domain));
    assertTrue(result.isValid(), () -> result.errors().toString());
    assertEquals(1, result.boundFieldCount());
    ((ObjectNode) field.get("_valueConstraints")).put("booleanType", "xsd:int");
    Path forged = writeArchive("forged.zip", envelope, field, arcs());
    assertFalse(ValueConstraintImportValidator.validateResourceArchives(List.of(domain, forged)).isValid());
  }

  @ParameterizedTest
  @ValueSource(strings = {"xsd:date", "xsd:time", "xsd:dateTime"})
  void verifiesDurationAndRepeatedTemporalSnapshots(String datatype) throws Exception {
    String durationId = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000042";
    String temporalId = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000043";
    String published = BiboStatus.PUBLISHED.getValue();
    ObjectNode duration = standaloneStringDoc(durationId, "1.0.0", published, null);
    duration.putObject("_valueConstraints").put("datatype", "xsd:duration").put("minValue", "PT0S");
    ObjectNode temporal = standaloneStringDoc(temporalId, "1.0.0", published, null);
    ObjectNode rules = temporal.putObject("_valueConstraints").put("datatype", datatype);
    if (datatype.equals("xsd:date")) rules.put("granularity", "day");
    else rules.put("granularity", "minute").put("timezoneEnabled", false);
    Path d = writeArchive("duration.zip", node(durationId, "value-constraint", "1.0.0", published, null), duration, arcs());
    Path t = writeArchive("temporal.zip", node(temporalId, "value-constraint", "1.0.0", published, null), temporal, arcs());
    var definitions = Map.of(durationId, duration, temporalId, temporal);
    String yaml = """
        type: template
        name: Timing
        children:
          - key: elapsed
            type: duration-field
            name: Elapsed
            constraint: {id: "%s", version: 1.0.0}
            configuration:
              propertyIri: https://example.org/properties/elapsed
          - key: event
            type: element
            name: Event
            configuration:
              propertyIri: https://example.org/properties/event
            children:
              - key: start
                type: temporal-field
                name: Start
                constraint: {id: "%s", version: 1.0.0}
                configuration:
                  propertyIri: https://example.org/properties/start
                  multiple: true
        """.formatted(durationId, temporalId);
    ObjectNode template = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(
        org.metadatacenter.util.artifact.ArtifactYamlTranscoder.yamlToJsonString(yaml, CedarResourceType.TEMPLATE, null,
            id -> java.util.Optional.of(new org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader()
                .readValueConstraintArtifact(definitions.get(id.toString()))), null));
    template.put("@id", TEMPLATE_ID);
    ObjectNode envelope = node(TEMPLATE_ID, "template", "1.0.0", BiboStatus.DRAFT.getValue(), null);
    ObjectNode field = (ObjectNode) template.at("/properties/elapsed").deepCopy();
    field.put("@id", FIELD_ID);
    Path direct = writeArchive("direct.zip", node(FIELD_ID, "field", "1.0.0", BiboStatus.DRAFT.getValue(), null), field, arcs());
    Path mixed = writeArchive("mixed.zip", envelope, template, arcs());
    var result = ValueConstraintImportValidator.validateResourceArchives(List.of(d, t, direct, mixed));
    assertTrue(result.isValid(), () -> result.errors().toString());
    assertEquals(3, result.boundFieldCount());

    ObjectNode altered = field.deepCopy();
    ((ObjectNode)altered.get("_valueConstraints")).put("minValue", "P1D");
    Path tampered = writeArchive("tampered.zip", node(FIELD_ID, "field", "1.0.0", BiboStatus.DRAFT.getValue(), null),
        altered, arcs());
    assertFalse(ValueConstraintImportValidator.validateResourceArchives(List.of(d, tampered)).isValid());
    ((ObjectNode)field.get("_valueConstraintRef")).put("id", temporalId);
    Path crossed = writeArchive("cross.zip", node(FIELD_ID, "field", "1.0.0", BiboStatus.DRAFT.getValue(), null), field, arcs());
    assertFalse(ValueConstraintImportValidator.validateResourceArchives(List.of(d, t, crossed)).isValid());
    ((ObjectNode)template.at("/properties/event/properties/start/items/_valueConstraints"))
        .put("temporalGranularity", datatype.equals("xsd:date") ? "year" : "second");
    Path changed = writeArchive("changed.zip", envelope, template, arcs());
    assertFalse(ValueConstraintImportValidator.validateResourceArchives(List.of(d, t, changed)).isValid());
    duration.putObject("_valueConstraints").put("datatype", "xsd:unknown");
    Path unknown = writeArchive("unknown.zip", node(durationId, "value-constraint", "1.0.0", published, null), duration, arcs());
    assertFalse(ValueConstraintImportValidator.validateResourceArchives(List.of(unknown)).isValid());
  }

  private Path writeArchive(String name, JsonNode node, JsonNode content, JsonNode incomingArcs) throws IOException {
    Path zipPath = tempDir.resolve(name);
    Map<String, JsonNode> entries = new LinkedHashMap<>();
    if (node != null) {
      entries.put(ImportExportConstants.NODE_SUFFIX, node);
    }
    if (content != null) {
      entries.put(ImportExportConstants.CONTENT_SUFFIX, content);
    }
    if (incomingArcs != null) {
      entries.put(ImportExportConstants.INCOMING_SUFFIX, incomingArcs);
    }
    try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zipPath))) {
      for (Map.Entry<String, JsonNode> e : entries.entrySet()) {
        out.putNextEntry(new ZipEntry(e.getKey()));
        out.write(JsonMapper.STRICT_MAPPER.writeValueAsString(e.getValue()).getBytes(StandardCharsets.UTF_8));
        out.closeEntry();
      }
    }
    return zipPath;
  }

  private static ObjectNode node(String id, String resourceType, String version, String status, String previousVersion) {
    ObjectNode n = JsonMapper.STRICT_MAPPER.createObjectNode();
    n.put("@id", id);
    n.put("resourceType", resourceType);
    if (version != null) {
      n.put("pav:version", version);
    }
    if (status != null) {
      n.put("bibo:status", status);
    }
    if (previousVersion != null) {
      n.putObject("pav:previousVersion").put("id", previousVersion);
    }
    return n;
  }

  private static ArrayNode arcs(ObjectNode... items) {
    ArrayNode arr = JsonMapper.STRICT_MAPPER.createArrayNode();
    for (ObjectNode item : items) {
      arr.add(item);
    }
    return arr;
  }

  private static ObjectNode arc(String sourceId, String targetId, String label) {
    return JsonMapper.STRICT_MAPPER.createObjectNode()
        .put("sourceId", sourceId)
        .put("targetId", targetId)
        .put("label", label);
  }

  private static ObjectNode standaloneStringDoc(String id, String version, String status, String previousVersion) {
    ObjectNode doc = JsonMapper.STRICT_MAPPER.createObjectNode();
    doc.put("@id", id);
    doc.put("@type", CedarResourceType.AtType.VALUE_CONSTRAINT);
    doc.set("@context", SchemaContexts.field());
    doc.put("schema:name", "Specimen identifier");
    doc.put("schema:schemaVersion", "1.7.0");
    doc.put("pav:version", version);
    doc.put("bibo:status", status);
    if (previousVersion != null) {
      doc.put("pav:previousVersion", previousVersion);
    }
    ObjectNode vc = doc.putObject("_valueConstraints");
    vc.put("datatype", "xsd:string");
    vc.put("minLength", 6);
    vc.put("maxLength", 16);
    vc.put("regex", "^SP-[A-Z0-9]+$");
    return doc;
  }

  private static ObjectNode standaloneNumericDoc(String id, String version, String status) {
    ObjectNode doc = JsonMapper.STRICT_MAPPER.createObjectNode();
    doc.put("@id", id);
    doc.put("@type", CedarResourceType.AtType.VALUE_CONSTRAINT);
    doc.set("@context", SchemaContexts.field());
    doc.put("schema:name", "Percentage");
    doc.put("schema:schemaVersion", "1.7.0");
    doc.put("pav:version", version);
    doc.put("bibo:status", status);
    ObjectNode vc = doc.putObject("_valueConstraints");
    vc.put("datatype", "xsd:decimal");
    vc.put("unit", "%");
    vc.put("minValue", 0);
    vc.put("maxValue", 100);
    vc.put("decimalPlaces", 1);
    return doc;
  }

  private static ObjectNode standaloneCodedDoc(String id, String version, String status) {
    ObjectNode doc = JsonMapper.STRICT_MAPPER.createObjectNode();
    doc.put("@id", id);
    doc.put("@type", CedarResourceType.AtType.VALUE_CONSTRAINT);
    doc.set("@context", SchemaContexts.field());
    doc.put("schema:name", "Epithelial cell types");
    doc.put("schema:schemaVersion", "1.7.0");
    doc.put("pav:version", version);
    doc.put("bibo:status", status);
    ObjectNode vc = doc.putObject("_valueConstraints");
    vc.put("datatype", "iri");
    ArrayNode values = vc.putArray("values");

    ObjectNode branch = values.addObject();
    branch.put("type", "branch");
    branch.put("sourceAcronym", "CL");
    branch.put("sourceName", "Cell Ontology");
    branch.put("sourceSystem", "bioportal");
    branch.put("termBaseIri", "http://purl.obolibrary.org/obo/CL_0000066");
    branch.put("termBaseLabel", "epithelial cell");
    branch.put("termMaxDepth", 0);
    branch.putObject("version")
        .put("id", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        .put("effectiveDate", "2026-07-01")
        .put("declaredVersion", "2026-07-01");

    ObjectNode cls = values.addObject();
    cls.put("type", "class");
    cls.put("sourceAcronym", "CL");
    cls.put("termIri", "http://purl.obolibrary.org/obo/CL_0000540");
    cls.put("termType", "class");
    cls.put("termLabel", "neuron");

    ObjectNode ont = values.addObject();
    ont.put("type", "ontology");
    ont.put("sourceAcronym", "DOID");
    ont.put("sourceName", "Human Disease Ontology");
    ont.put("sourceUri", "https://data.bioontology.org/ontologies/DOID");
    ont.set("version", doidPin());
    return doc;
  }

  private static ObjectNode doidPin() {
    return JsonMapper.STRICT_MAPPER.createObjectNode()
        .put("id", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
        .put("effectiveDate", "2026-06-01")
        .put("declaredVersion", "2026-06-01");
  }

  private static ObjectNode boundTextFieldDoc(String id, String vcId, String vcVersion) {
    ObjectNode field = JsonMapper.STRICT_MAPPER.createObjectNode();
    field.put("@id", id);
    field.put("@type", CedarResourceType.AtType.FIELD);
    field.put("schema:name", "Specimen ID at collection");
    field.put("schema:schemaVersion", "1.7.0");
    field.put("$schema", "http://json-schema.org/draft-04/schema#");
    field.put("title", "Question");
    field.put("schema:description", "An independently named question");
    field.set("@context", SchemaContexts.field());
    field.putObject("_ui").put("inputType", "textfield");
    field.putObject("properties").putObject("@value").put("type", "string");
    field.putObject("_valueConstraintRef").put("id", vcId).put("version", vcVersion);
    ObjectNode vc = field.putObject("_valueConstraints");
    vc.put("requiredValue", false);
    vc.put("minLength", 6);
    vc.put("maxLength", 16);
    vc.put("regex", "^SP-[A-Z0-9]+$");
    return field;
  }

  private static ObjectNode boundNumericFieldDoc(String vcId, String vcVersion) {
    ObjectNode field = JsonMapper.STRICT_MAPPER.createObjectNode();
    field.put("@type", CedarResourceType.AtType.FIELD);
    field.put("schema:name", "Cell viability");
    field.put("schema:schemaVersion", "1.7.0");
    field.put("$schema", "http://json-schema.org/draft-04/schema#");
    field.put("title", "Question");
    field.put("schema:description", "An independently named question");
    field.set("@context", SchemaContexts.field());
    field.putObject("_ui").put("inputType", "numeric");
    field.putObject("properties").putObject("@value").put("type", "string");
    field.putObject("_valueConstraintRef").put("id", vcId).put("version", vcVersion);
    ObjectNode vc = field.putObject("_valueConstraints");
    vc.put("requiredValue", false);
    vc.put("numberType", "xsd:decimal");
    vc.put("unitOfMeasure", "%");
    vc.put("minValue", 0);
    vc.put("maxValue", 100);
    vc.put("decimalPlace", 1);
    return field;
  }

  private static ObjectNode boundCodedFieldDoc(String vcId, String vcVersion) {
    ObjectNode field = JsonMapper.STRICT_MAPPER.createObjectNode();
    field.put("@type", CedarResourceType.AtType.FIELD);
    field.put("schema:name", "Cell type");
    field.put("schema:schemaVersion", "1.7.0");
    field.put("$schema", "http://json-schema.org/draft-04/schema#");
    field.put("title", "Question");
    field.put("schema:description", "An independently named question");
    field.set("@context", SchemaContexts.field());
    field.putObject("_ui").put("inputType", "textfield");
    field.putObject("properties").putObject("@id").put("type", "string");
    field.putObject("_valueConstraintRef").put("id", vcId).put("version", vcVersion);
    ObjectNode vc = field.putObject("_valueConstraints");
    vc.put("requiredValue", false);

    ObjectNode branch = vc.putArray("branches").addObject();
    branch.put("uri", "http://purl.obolibrary.org/obo/CL_0000066");
    branch.put("source", "Cell Ontology");
    branch.put("acronym", "CL");
    branch.put("name", "epithelial cell");
    branch.put("maxDepth", 0);
    branch.put("sourceSystem", "bioportal");
    branch.putObject("version")
        .put("id", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        .put("effectiveDate", "2026-07-01")
        .put("declaredVersion", "2026-07-01");

    ObjectNode cls = vc.putArray("classes").addObject();
    cls.put("uri", "http://purl.obolibrary.org/obo/CL_0000540");
    cls.put("source", "CL");
    cls.put("prefLabel", "neuron");
    cls.put("label", "neuron");
    cls.put("type", "OntologyClass");

    ObjectNode ont = vc.putArray("ontologies").addObject();
    ont.put("uri", "https://data.bioontology.org/ontologies/DOID");
    ont.put("acronym", "DOID");
    ont.put("name", "Human Disease Ontology");
    ont.set("version", doidPin());
    return field;
  }

  @Test
  void acceptsComposedDefinitionsAndBoundComposedFieldsAndRestoresReferencedDefinitionsFirst() throws Exception {
    Path folder = writeArchive("folder.zip", node(FOLDER_ID, "folder", null, null, null), null, arcs());
    ObjectNode approved = standaloneCodedDoc(VC_APPROVED_ID, "2.0.0", PUBLISHED);
    ObjectNode withdrawn = standaloneCodedDoc(VC_WITHDRAWN_ID, "1.1.0", PUBLISHED);
    ObjectNode composed = composedDoc(VC_COMPOSED_ID, "1.0.0", PUBLISHED);
    // A second level: the chain refers to the composed definition and intersects within its exclusion.
    ObjectNode chain = standaloneCodedDoc(VC_CHAIN_ID, "1.0.0", PUBLISHED);
    ObjectNode chainRules = (ObjectNode) chain.get("_valueConstraints");
    chainRules.putArray("values").add(reference(VC_COMPOSED_ID, "1.0.0")).add(classOperand());
    chainRules.putArray("exclude").add(intersection(ontologyOperand(), reference(VC_APPROVED_ID, "2.0.0")));
    // A draft successor of the composed definition depends on both its predecessor and a referenced definition.
    String successorId = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000013";
    ObjectNode successor = composedDoc(successorId, "1.1.0", DRAFT);
    successor.put("pav:previousVersion", VC_COMPOSED_ID);

    Path approvedArchive = definitionArchive("approved.zip", approved);
    Path withdrawnArchive = definitionArchive("withdrawn.zip", withdrawn);
    Path composedArchive = definitionArchive("composed.zip", composed);
    Path chainArchive = definitionArchive("chain.zip", chain);
    Path successorArchive = definitionArchive("successor.zip", successor);

    var definitions = Map.of(VC_APPROVED_ID, approved, VC_WITHDRAWN_ID, withdrawn, VC_COMPOSED_ID, composed,
        VC_CHAIN_ID, chain);
    ObjectNode field = boundComposedField(VC_COMPOSED_ID, definitions);
    assertTrue(field.at("/_valueConstraints/exclude/0/resolved").isObject(), field::toString);
    Path fieldArchive = writeArchive("composed-field.zip",
        node(FIELD_ID, "field", "1.0.0", DRAFT, null), field, arcs());
    String yaml = """
        type: template
        name: Cells
        children:
          - key: cellElement
            type: element
            name: Cell
            configuration:
              propertyIri: https://example.org/properties/cellElement
            children:
              - key: cellType
                type: controlled-term-field
                name: Cell type
                constraint: {id: "%s", version: 1.0.0}
                configuration:
                  propertyIri: https://example.org/properties/cellType
                  multiple: true
        """.formatted(VC_CHAIN_ID);
    ObjectNode template = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(
        org.metadatacenter.util.artifact.ArtifactYamlTranscoder.yamlToJsonString(yaml, CedarResourceType.TEMPLATE, null,
            resolverOf(definitions), null));
    template.put("@id", TEMPLATE_ID);
    Path templateArchive = writeArchive("template.zip",
        node(TEMPLATE_ID, "template", "1.0.0", DRAFT, null), template, arcs());

    var result = ValueConstraintImportValidator.validateResourceArchives(List.of(templateArchive, fieldArchive,
        successorArchive, chainArchive, composedArchive, withdrawnArchive, approvedArchive, folder));

    assertTrue(result.isValid(), () -> "unexpected errors: " + result.errors());
    assertEquals(5, result.valueConstraintCount());
    assertEquals(2, result.boundFieldCount());
    assertEquals(List.of(folder, withdrawnArchive, approvedArchive, composedArchive, successorArchive, chainArchive,
        fieldArchive, templateArchive), result.restoreOrder());

    // Each composed snapshot is checked whole, including what each reference resolved to.
    ObjectNode tampered = field.deepCopy();
    ((ArrayNode) tampered.at("/_valueConstraints/exclude/0/resolved/values")).remove(2);
    Path tamperedArchive = writeArchive("tampered-composed.zip",
        node(FIELD_ID, "field", "1.0.0", DRAFT, null), tampered, arcs());
    var refused = ValueConstraintImportValidator.validateResourceArchives(
        List.of(approvedArchive, withdrawnArchive, composedArchive, tamperedArchive));
    assertTrue(refused.errors().stream().anyMatch(e -> e.startsWith(tamperedArchive + ": ")
        && e.contains("bound controlled-term field effective rules could not be verified")), () -> "" + refused.errors());
  }

  @Test
  void refusesAReferenceToAMissingDraftMisversionedOrNonCodedDefinition() throws Exception {
    Path approved = definitionArchive("approved.zip", standaloneCodedDoc(VC_APPROVED_ID, "2.0.0", PUBLISHED));
    Path withdrawn = definitionArchive("withdrawn.zip", standaloneCodedDoc(VC_WITHDRAWN_ID, "1.1.0", PUBLISHED));
    Path composed = definitionArchive("composed.zip", composedDoc(VC_COMPOSED_ID, "1.0.0", PUBLISHED));
    var control = ValueConstraintImportValidator.validateResourceArchives(List.of(approved, withdrawn, composed));
    assertTrue(control.isValid(), () -> "" + control.errors());

    var missing = ValueConstraintImportValidator.validateResourceArchives(List.of(approved, composed));
    assertReferenceRefused(missing, composed, VC_WITHDRAWN_ID, "1.1.0",
        "identifies a value constraint the import does not hold");

    Path draft = definitionArchive("draft.zip", standaloneCodedDoc(VC_WITHDRAWN_ID, "1.1.0", DRAFT));
    var notPublished = ValueConstraintImportValidator.validateResourceArchives(List.of(approved, draft, composed));
    assertReferenceRefused(notPublished, composed, VC_WITHDRAWN_ID, "1.1.0",
        "identifies a value constraint that is not published (status 'bibo:draft')");

    Path later = definitionArchive("later.zip", standaloneCodedDoc(VC_APPROVED_ID, "2.0.1", PUBLISHED));
    var misversioned = ValueConstraintImportValidator.validateResourceArchives(List.of(later, withdrawn, composed));
    assertReferenceRefused(misversioned, composed, VC_APPROVED_ID, "2.0.0",
        "does not match the version '2.0.1' the import holds");

    Path text = definitionArchive("text.zip", standaloneStringDoc(VC_APPROVED_ID, "2.0.0", PUBLISHED, null));
    var notCoded = ValueConstraintImportValidator.validateResourceArchives(List.of(text, withdrawn, composed));
    assertReferenceRefused(notCoded, composed, VC_APPROVED_ID, "2.0.0",
        "identifies a value constraint of datatype 'xsd:string'; a reference identifies only one of datatype 'iri'");
  }

  @Test
  void refusesACycleOfReferencesAndASelfReference() throws Exception {
    ObjectNode first = standaloneCodedDoc(VC_COMPOSED_ID, "1.0.0", PUBLISHED);
    ((ArrayNode) first.at("/_valueConstraints/values")).add(reference(VC_CHAIN_ID, "1.0.0"));
    ObjectNode second = standaloneCodedDoc(VC_CHAIN_ID, "1.0.0", PUBLISHED);
    ((ObjectNode) second.get("_valueConstraints")).putArray("exclude")
        .add(intersection(classOperand(), reference(VC_COMPOSED_ID, "1.0.0")));
    Path a = definitionArchive("cycle-a.zip", first);
    Path b = definitionArchive("cycle-b.zip", second);
    var cycle = ValueConstraintImportValidator.validateResourceArchives(List.of(a, b));
    assertFalse(cycle.isValid());
    assertTrue(cycle.restoreOrder().isEmpty());
    for (Path archive : List.of(a, b)) {
      assertTrue(cycle.errors().stream().anyMatch(e -> e.startsWith(archive + ": references of value constraint")
          && e.contains("refers, directly or through others, to itself")), () -> archive + " in " + cycle.errors());
    }

    ObjectNode self = standaloneCodedDoc(VC_CODED_ID, "1.0.0", PUBLISHED);
    ((ObjectNode) self.get("_valueConstraints")).putArray("exclude").add(reference(VC_CODED_ID, "1.0.0"));
    Path selfArchive = definitionArchive("self.zip", self);
    var selfResult = ValueConstraintImportValidator.validateResourceArchives(List.of(selfArchive));
    assertTrue(selfResult.errors().stream().anyMatch(e -> e.startsWith(selfArchive + ": ")
        && e.contains("cannot refer to itself")), () -> "" + selfResult.errors());
  }

  @Test
  void refusesAPredecessorAndAReferenceThatTogetherFormACycle() throws Exception {
    // Each graph alone is acyclic: the successor follows its predecessor, and the predecessor refers to the successor.
    ObjectNode predecessor = standaloneCodedDoc(VC_COMPOSED_ID, "1.0.0", PUBLISHED);
    ((ArrayNode) predecessor.at("/_valueConstraints/values")).add(reference(VC_CHAIN_ID, "2.0.0"));
    ObjectNode successor = standaloneCodedDoc(VC_CHAIN_ID, "2.0.0", PUBLISHED);
    successor.put("pav:previousVersion", VC_COMPOSED_ID);
    Path first = definitionArchive("predecessor.zip", predecessor);
    Path second = definitionArchive("successor.zip", successor);

    var result = ValueConstraintImportValidator.validateResourceArchives(List.of(first, second));

    assertFalse(result.isValid());
    assertTrue(result.restoreOrder().isEmpty());
    assertTrue(result.errors().stream().anyMatch(e -> e.startsWith(first + ": ")
        && e.contains("depends on itself through its pav:previousVersion and reference dependencies")),
        () -> "" + result.errors());
  }

  @Test
  void refusesAReferenceChainDeeperThanTheProjectionLimit() throws Exception {
    int depth = org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintProjection.Limits.DEFAULT.maxDepth() + 1;
    List<Path> archives = new java.util.ArrayList<>();
    for (int i = 0; i <= depth; i++) {
      ObjectNode doc = standaloneCodedDoc(chainId(i), "1.0.0", PUBLISHED);
      if (i < depth) {
        ((ArrayNode) doc.at("/_valueConstraints/values")).add(reference(chainId(i + 1), "1.0.0"));
      }
      archives.add(definitionArchive("chain-" + i + ".zip", doc));
    }
    var refused = ValueConstraintImportValidator.validateResourceArchives(archives);
    assertTrue(refused.errors().stream().anyMatch(e -> e.startsWith(archives.get(0) + ": ")
        && e.contains("references nest deeper than")), () -> "" + refused.errors());

    var withinLimit = ValueConstraintImportValidator.validateResourceArchives(archives.subList(1, archives.size()));
    assertTrue(withinLimit.isValid(), () -> "" + withinLimit.errors());
    List<Path> deepestFirst = new java.util.ArrayList<>(archives.subList(1, archives.size()));
    java.util.Collections.reverse(deepestFirst);
    assertEquals(deepestFirst, withinLimit.restoreOrder());
  }

  @Test
  void refusesComposedRulesOnAnUnboundField() throws Exception {
    Path approved = definitionArchive("approved.zip", standaloneCodedDoc(VC_APPROVED_ID, "2.0.0", PUBLISHED));
    Path withdrawn = definitionArchive("withdrawn.zip", standaloneCodedDoc(VC_WITHDRAWN_ID, "1.1.0", PUBLISHED));
    ObjectNode composed = composedDoc(VC_COMPOSED_ID, "1.0.0", PUBLISHED);
    Path composedArchive = definitionArchive("composed.zip", composed);
    ObjectNode bound = boundComposedField(VC_COMPOSED_ID, Map.of(VC_APPROVED_ID,
        standaloneCodedDoc(VC_APPROVED_ID, "2.0.0", PUBLISHED), VC_WITHDRAWN_ID,
        standaloneCodedDoc(VC_WITHDRAWN_ID, "1.1.0", PUBLISHED), VC_COMPOSED_ID, composed));

    // The same snapshot, detached from the definition it came from.
    ObjectNode detached = bound.deepCopy();
    detached.remove(ModelNodeNames.VALUE_CONSTRAINT_REF);
    detached.put("schema:schemaVersion", "1.6.0");
    Path detachedArchive = writeArchive("detached.zip", node(FIELD_ID, "field", "1.0.0", DRAFT, null), detached, arcs());
    // An inline field that states only a top-level exclusion.
    ObjectNode excluding = boundCodedFieldDoc(VC_CODED_ID, "1.0.0");
    excluding.remove(ModelNodeNames.VALUE_CONSTRAINT_REF);
    excluding.put("schema:schemaVersion", "1.6.0");
    ((ObjectNode) excluding.get("_valueConstraints")).putArray("exclude").add(classOperand());
    Path excludingArchive = writeArchive("excluding.zip", node(FIELD_ID + "x", "field", "1.0.0", DRAFT, null),
        excluding, arcs());

    var result = ValueConstraintImportValidator.validateResourceArchives(
        List.of(approved, withdrawn, composedArchive, detachedArchive, excludingArchive));

    assertFalse(result.isValid());
    assertTrue(result.errors().stream().anyMatch(e -> e.startsWith(detachedArchive + ": ")
        && e.contains("unbound field at / must not carry '_valueConstraints.values'")), () -> "" + result.errors());
    assertTrue(result.errors().stream().anyMatch(e -> e.startsWith(detachedArchive + ": ")
        && e.contains("unbound field at / must not carry '_valueConstraints.exclude'")), () -> "" + result.errors());
    assertTrue(result.errors().stream().anyMatch(e -> e.startsWith(excludingArchive + ": ")
        && e.contains("unbound field at / must not carry '_valueConstraints.exclude'")), () -> "" + result.errors());
    assertFalse(result.errors().stream().anyMatch(e -> e.startsWith(excludingArchive + ": ")
        && e.contains("'_valueConstraints.values'")), () -> "" + result.errors());
  }

  @Test
  void refusesRetiredPerSourceExclusionsOnAStandaloneDefinition() throws Exception {
    ObjectNode doc = standaloneCodedDoc(VC_CODED_ID, "1.0.0", DRAFT);
    ((ObjectNode) doc.at("/_valueConstraints/values/2")).putArray("exclusions").add("http://purl.obolibrary.org/obo/DOID_4");
    Path archive = writeArchive("exclusions.zip", node(VC_CODED_ID, "value-constraint", "1.0.0", DRAFT, null), doc, arcs());
    var result = ValueConstraintImportValidator.validateResourceArchives(List.of(archive));
    assertTrue(result.errors().stream().anyMatch(error -> error.contains(
        "retired per-source 'exclusions' at _valueConstraints.values[2]")), () -> "" + result.errors());
  }

  @Test
  void refusesRetiredStandaloneValueSetOperands() throws Exception {
    String status = BiboStatus.DRAFT.getValue();
    ObjectNode doc = standaloneCodedDoc(VC_CODED_ID, "1.0.0", status);
    ((ArrayNode) doc.at("/_valueConstraints/values")).addObject()
        .put("type", "valueSet").put("sourceAcronym", "CADSR-VS")
        .put("termBaseIri", "https://cadsr.example.org/vs/1").put("termBaseLabel", "Example Value Set");
    Path archive = writeArchive("retired.zip", node(VC_CODED_ID, "value-constraint", "1.0.0", status, null), doc, arcs());
    var result = ValueConstraintImportValidator.validateResourceArchives(List.of(archive));
    assertTrue(result.errors().stream().anyMatch(error -> error.contains(
        "unsupported coded entry type 'valueSet' at _valueConstraints.values[3]")), () -> "" + result.errors());
  }

  private static void assertReferenceRefused(ValueConstraintImportValidator.ValidationResult result, Path archive,
                                             String targetId, String version, String reason) {
    String expected = archive + ": reference to '" + targetId + "' (version " + version + ") " + reason;
    assertFalse(result.isValid(), expected);
    assertTrue(result.errors().contains(expected), () -> "expected '" + expected + "' in " + result.errors());
    assertTrue(result.restoreOrder().isEmpty(), "a refused import has no restore order");
  }

  private Path definitionArchive(String name, ObjectNode doc) throws IOException {
    String id = doc.get("@id").asText();
    String previous = doc.hasNonNull("pav:previousVersion") ? doc.get("pav:previousVersion").asText() : null;
    return writeArchive(name, node(id, "value-constraint", doc.get("pav:version").asText(),
        doc.get("bibo:status").asText(), previous), doc, arcs());
  }

  private static String chainId(int i) {
    return "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-%012d".formatted(1000 + i);
  }

  private static org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintResolver resolverOf(
      Map<String, ObjectNode> definitions) {
    return id -> java.util.Optional.ofNullable(definitions.get(id.toString()))
        .map(new org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader()::readValueConstraintArtifact);
  }

  /** A controlled-term field bound to {@code id}, with the snapshot the projection makes from {@code definitions}. */
  private static ObjectNode boundComposedField(String id, Map<String, ObjectNode> definitions) throws IOException {
    String yaml = """
        type: controlled-term-field
        name: Cell type
        constraint: {id: "%s", version: 1.0.0}
        """.formatted(id);
    ObjectNode field = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(
        org.metadatacenter.util.artifact.ArtifactYamlTranscoder.yamlToJsonString(yaml, CedarResourceType.FIELD, null,
            resolverOf(definitions), null));
    field.put("@id", FIELD_ID);
    return field;
  }

  /**
   * A composed coded definition: an intersection of a pinned branch with a reference to the approved definition,
   * an unpinned class, and an exclusion of the withdrawn definition.
   */
  private static ObjectNode composedDoc(String id, String version, String status) {
    ObjectNode doc = standaloneCodedDoc(id, version, status);
    ObjectNode rules = (ObjectNode) doc.get("_valueConstraints");
    rules.putArray("values").add(intersection(branchOperand(), reference(VC_APPROVED_ID, "2.0.0"))).add(classOperand());
    rules.putArray("exclude").add(reference(VC_WITHDRAWN_ID, "1.1.0"));
    return doc;
  }

  private static ObjectNode branchOperand() {
    return (ObjectNode) standaloneCodedDoc(VC_CODED_ID, "1.0.0", DRAFT).at("/_valueConstraints/values/0");
  }

  private static ObjectNode classOperand() {
    return (ObjectNode) standaloneCodedDoc(VC_CODED_ID, "1.0.0", DRAFT).at("/_valueConstraints/values/1");
  }

  private static ObjectNode ontologyOperand() {
    return (ObjectNode) standaloneCodedDoc(VC_CODED_ID, "1.0.0", DRAFT).at("/_valueConstraints/values/2");
  }

  private static ObjectNode reference(String id, String version) {
    return JsonMapper.STRICT_MAPPER.createObjectNode().put("type", "reference").put("id", id).put("version", version);
  }

  private static ObjectNode intersection(ObjectNode... operands) {
    ObjectNode intersection = JsonMapper.STRICT_MAPPER.createObjectNode().put("type", "intersection");
    ArrayNode of = intersection.putArray("of");
    for (ObjectNode operand : operands) {
      of.add(operand);
    }
    return intersection;
  }
}
