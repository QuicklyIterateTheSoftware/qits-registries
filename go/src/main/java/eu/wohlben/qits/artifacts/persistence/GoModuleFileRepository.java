package eu.wohlben.qits.artifacts.persistence;

import eu.wohlben.qits.artifacts.entity.GoModuleFile;
import eu.wohlben.qits.artifacts.entity.GoModuleFileId;
import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Panache DAO for {@link GoModuleFile}, keyed by {@code (repository, module, version, kind)}. */
@ApplicationScoped
public class GoModuleFileRepository implements PanacheRepositoryBase<GoModuleFile, GoModuleFileId> {

  public Optional<GoModuleFile> findOne(
      String repository, String modulePath, String version, String kind) {
    return findByIdOptional(new GoModuleFileId(repository, modulePath, version, kind));
  }

  /**
   * Writes one file and lets the primary key decide whether it was already there: the flush makes a
   * duplicate fail here, where the caller can absorb it. {@code MavenArtifactRepository.store}
   * explains why this replaced a check-then-insert.
   *
   * @throws jakarta.persistence.PersistenceException the file is already recorded
   */
  public void store(
      String repository,
      String modulePath,
      String version,
      String kind,
      String blobId,
      long sizeBytes,
      String goModSha256,
      Instant createdAt) {
    GoModuleFile row = new GoModuleFile();
    row.repository = repository;
    row.modulePath = modulePath;
    row.version = version;
    row.kind = kind;
    row.blobId = blobId;
    row.sizeBytes = sizeBytes;
    row.goModSha256 = goModSha256;
    row.createdAt = createdAt;
    persist(row);
    flush();
  }

  /** {@code (version, kind, createdAt)} for every file of one module. */
  public List<Object[]> listFiles(String repository, String modulePath) {
    return getEntityManager()
        .createQuery(
            "select f.version, f.kind, f.createdAt from GoModuleFile f"
                + " where f.repository = :repository and f.modulePath = :modulePath",
            Object[].class)
        .setParameter("repository", repository)
        .setParameter("modulePath", modulePath)
        .getResultList();
  }

  /** Every file of one version — what a collection of that version removes. */
  public List<GoModuleFile> listVersion(String repository, String modulePath, String version) {
    return list(
        "repository = ?1 and modulePath = ?2 and version = ?3", repository, modulePath, version);
  }

  /** Removes every row of one file and says how many there were (see the maven twin). */
  public long deleteEveryRowAt(String repository, String modulePath, String version, String kind) {
    return delete(
        "repository = ?1 and modulePath = ?2 and version = ?3 and kind = ?4",
        repository, modulePath, version, kind);
  }

  /** Moves {@code accessed_at} on one file, only if the stored value is older than {@code cutoff}. */
  public long touch(
      String repository, String modulePath, String version, String kind, Instant cutoff,
      Instant now) {
    return update(
        "accessedAt = ?1 where repository = ?2 and modulePath = ?3 and version = ?4 and kind = ?5"
            + " and (accessedAt is null or accessedAt <= ?6)",
        now, repository, modulePath, version, kind, cutoff);
  }

  /** {@code (modulePath, version, kind, accessedAt, createdAt)} for every file — a GC plan's enumeration. */
  public List<Object[]> listAll(String repository) {
    return getEntityManager()
        .createQuery(
            "select f.modulePath, f.version, f.kind, f.accessedAt, f.createdAt from GoModuleFile f"
                + " where f.repository = :repository"
                + " order by f.modulePath, f.version, f.kind",
            Object[].class)
        .setParameter("repository", repository)
        .getResultList();
  }

  /** The files one repository holds — the explorer's count. */
  public long countByRepository(String repository) {
    return count("repository = ?1", repository);
  }

  /** The distinct {@code (blobId, sizeBytes)} pairs one repository references — the census's half. */
  public List<Object[]> listDistinctBlobs(String repository) {
    return getEntityManager()
        .createQuery(
            "select distinct f.blobId, f.sizeBytes from GoModuleFile f"
                + " where f.repository = :repository",
            Object[].class)
        .setParameter("repository", repository)
        .getResultList();
  }
}
