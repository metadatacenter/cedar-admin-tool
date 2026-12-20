package org.metadatacenter.admin.task;

import org.junit.jupiter.api.Test;
import org.metadatacenter.model.RelationLabel;
import org.metadatacenter.model.folderserver.FolderServerArc;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImpexExportAllIncomingArcsTest {

  @Test
  void allowsEmptyAndRecognizedRelationships() {
    assertTrue(ImpexExportAll.completeIncomingArcs(List.of()));
    for (RelationLabel label : RelationLabel.values()) {
      assertTrue(ImpexExportAll.completeIncomingArcs(List.of(new FolderServerArc("a", label, "b"))));
    }
  }

  @Test
  void oneUnrecoverableRelationshipInvalidatesTheArchive() {
    var owner = new FolderServerArc("a", RelationLabel.OWNS, "b");
    assertFalse(ImpexExportAll.completeIncomingArcs(List.of(owner, new FolderServerArc("a", null, "b"))));
    assertFalse(ImpexExportAll.completeIncomingArcs(List.of(new FolderServerArc(" ", RelationLabel.OWNS, "b"))));
    assertFalse(ImpexExportAll.completeIncomingArcs(List.of(new FolderServerArc("a", RelationLabel.OWNS, ""))));
    assertFalse(ImpexExportAll.completeIncomingArcs(Collections.singletonList(null)));
    assertFalse(ImpexExportAll.completeIncomingArcs("invalid"));
  }
}
