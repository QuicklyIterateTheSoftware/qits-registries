package eu.wohlben.qits.artifacts.entity;

import java.io.Serializable;
import java.util.Objects;

/** The composite key of {@link GoProxyDocument}. */
public class GoProxyDocumentId implements Serializable {

  public String repository;
  public String modulePath;
  public String name;

  public GoProxyDocumentId() {}

  public GoProxyDocumentId(String repository, String modulePath, String name) {
    this.repository = repository;
    this.modulePath = modulePath;
    this.name = name;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof GoProxyDocumentId id
        && Objects.equals(repository, id.repository)
        && Objects.equals(modulePath, id.modulePath)
        && Objects.equals(name, id.name);
  }

  @Override
  public int hashCode() {
    return Objects.hash(repository, modulePath, name);
  }
}
