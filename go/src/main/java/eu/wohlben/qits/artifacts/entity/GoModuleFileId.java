package eu.wohlben.qits.artifacts.entity;

import java.io.Serializable;
import java.util.Objects;

/** The composite key of {@link GoModuleFile}. A class, because Hibernate needs a no-arg constructor. */
public class GoModuleFileId implements Serializable {

  public String repository;
  public String modulePath;
  public String version;
  public String kind;

  public GoModuleFileId() {}

  public GoModuleFileId(String repository, String modulePath, String version, String kind) {
    this.repository = repository;
    this.modulePath = modulePath;
    this.version = version;
    this.kind = kind;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof GoModuleFileId id
        && Objects.equals(repository, id.repository)
        && Objects.equals(modulePath, id.modulePath)
        && Objects.equals(version, id.version)
        && Objects.equals(kind, id.kind);
  }

  @Override
  public int hashCode() {
    return Objects.hash(repository, modulePath, version, kind);
  }
}
