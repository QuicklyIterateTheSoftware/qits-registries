package eu.wohlben.qits.artifacts.persistence;

import eu.wohlben.qits.artifacts.entity.GoModuleVersion;
import eu.wohlben.qits.artifacts.entity.GoModuleVersionId;
import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Optional;

/** Panache DAO for {@link GoModuleVersion}, the per-version publish lock. */
@ApplicationScoped
public class GoModuleVersionRepository
    implements PanacheRepositoryBase<GoModuleVersion, GoModuleVersionId> {

  /** Inserts the lock row; the primary key decides a race. Flushed so a duplicate fails here. */
  public void create(String repository, String modulePath, String version, Instant createdAt) {
    GoModuleVersion row = new GoModuleVersion();
    row.repository = repository;
    row.modulePath = modulePath;
    row.version = version;
    row.createdAt = createdAt;
    persist(row);
    flush();
  }

  /** {@code SELECT … FOR UPDATE} on the row, held until the caller's transaction ends. */
  public Optional<GoModuleVersion> lock(String repository, String modulePath, String version) {
    return findByIdOptional(
        new GoModuleVersionId(repository, modulePath, version), LockModeType.PESSIMISTIC_WRITE);
  }

  public long deleteVersion(String repository, String modulePath, String version) {
    return delete(
        "repository = ?1 and modulePath = ?2 and version = ?3", repository, modulePath, version);
  }
}
