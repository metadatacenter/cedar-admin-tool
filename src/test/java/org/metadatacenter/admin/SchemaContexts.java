package org.metadatacenter.admin;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.metadatacenter.artifacts.model.core.TextField;
import org.metadatacenter.artifacts.model.renderer.JsonArtifactRenderer;

/** The complete {@code @context} of a schema artifact, for a test that writes the rest of one by hand. */
public final class SchemaContexts {

  private SchemaContexts() {
  }

  /** A field's, other than a static field's, which is also a standalone value constraint's. */
  public static ObjectNode field() {
    return (ObjectNode) new JsonArtifactRenderer()
        .renderFieldSchemaArtifact(TextField.builder().withName("Any").build()).get("@context");
  }
}
