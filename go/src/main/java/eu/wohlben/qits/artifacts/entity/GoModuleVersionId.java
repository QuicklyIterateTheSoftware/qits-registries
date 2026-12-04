package eu.wohlben.qits.artifacts.entity;

import java.io.Serializable;
import java.util.Objects;

/** The composite key of {@link GoModuleVersion}. */
public class GoModuleVersionId implements Serializable {

  public String repository;
  public String modulePath;
  public String version;

  public GoModuleVersionId() {}

  public GoModuleVersionId(String repository, String modulePath, String version) {
    this.repository = repository;
    this.modulePath = modulePath;
    this.version = version;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof GoModuleVersionId id
        && Objects.equals(repository, id.repository)
        && Objects.equals(modulePath, id.modulePath)
        && Objects.equals(version, id.version);
  }

  @Override
  public int hashCode() {
    return Objects.hash(repository, modulePath, version);
  }
}
