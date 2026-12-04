package eu.wohlben.qits.artifacts.control;

import eu.wohlben.qits.artifacts.entity.GoModuleFile;
import eu.wohlben.qits.artifacts.entity.GoProxyDocument;
import eu.wohlben.qits.artifacts.error.GoException;
import eu.wohlben.qits.artifacts.persistence.GoModuleFileRepository;
import eu.wohlben.qits.artifacts.persistence.GoModuleVersionRepository;
import eu.wohlben.qits.artifacts.persistence.GoProxyDocumentRepository;
import eu.wohlben.qits.blobstore.entity.ArtifactRepository;
import eu.wohlben.qits.blobstore.entity.RepositoryTypeProfile;
import eu.wohlben.qits.blobstore.persistence.ArtifactRepositoryRepository;
import eu.wohlben.qits.db.DbRetry;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.control.ActivateRequestContext;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.jboss.logging.Logger;

/**
 * The Go repository's database work, as complete units of work.
 *
 * <p>Every public method is annotated for {@code MavenRegistryService}'s reason: the callers are raw
 * Vert.x handlers with no CDI request context and no transaction. File bytes stay outside: the
 * route stages them into {@code BlobStore} before anything here runs.
 */
@ApplicationScoped
public class GoRegistryService {

  private static final Logger LOG = Logger.getLogger(GoRegistryService.class);

  @Inject ArtifactRepositoryRepository repositories;
  @Inject GoModuleFileRepository files;
  @Inject GoProxyDocumentRepository documents;
  @Inject GoModuleVersionRepository versions;
  @Inject GoAccessTracker accessTracker;

  /** A stored file, flattened for the serve path. */
  public record StoredFile(String blobId, long sizeBytes, Instant createdAt, String goModSha256) {}

  /** One file of a module: which version, which kind, when it landed. */
  public record FileRef(String version, String kind, Instant createdAt) {}

  /** A cached {@code @v/list} or {@code @latest}: upstream's body, its validators, its age. */
  public record CachedDocument(String doc, String etag, String lastModified, Instant fetchedAt) {}

  /**
   * Resolves the first path segment after {@code /artifacts/go/} to a Go-typed repository row. An
   * unknown or wrong-typed name is a 404 naming how to create one; repositories are never created
   * implicitly.
   *
   * @return which of the two Go types the repository is
   */
  @ActivateRequestContext
  public String requireGoRepository(String name) {
    return DbRetry.call(
        "go repository lookup for " + name,
        () -> {
          ArtifactRepository repository = name == null ? null : repositories.findById(name);
          if (repository == null
              || (!GoModulesProfile.KEY.equals(repository.type)
                  && !GoProxyProfile.KEY.equals(repository.type))) {
            throw new GoException(
                404,
                "no such go repository '"
                    + name
                    + "'; create it with PUT /artifacts/api/repositories/"
                    + name
                    + " {\"type\":\"go-modules\"} (or \"go-proxy\")");
          }
          return repository.type;
        });
  }

  @ActivateRequestContext
  public Optional<StoredFile> findFile(
      String repository, String modulePath, String version, String kind) {
    return files
        .findOne(repository, modulePath, version, kind)
        .map(row -> new StoredFile(row.blobId, row.sizeBytes, row.createdAt, row.goModSha256));
  }

  /** Every file one module has in one repository. */
  @ActivateRequestContext
  public List<FileRef> listFiles(String repository, String modulePath) {
    return files.listFiles(repository, modulePath).stream()
        .map(row -> new FileRef((String) row[0], (String) row[1], (Instant) row[2]))
        .toList();
  }

  /** Records that a GET served this stored file; coalesced in {@link GoAccessTracker}. */
  @ActivateRequestContext
  public void touchFile(String repository, String modulePath, String version, String kind) {
    accessTracker.touchGoModuleFile(
        repository, modulePath, version, kind, Instant.now().truncatedTo(ChronoUnit.MICROS));
  }

  /**
   * A check that must see the version's other files as they stand when this file is written — run
   * under the version's lock, inside the transaction that writes the file. It may read rows
   * ({@link #findFile}) but not blobs: the blob store keeps its own connections and must not be
   * used inside this transaction.
   */
  @FunctionalInterface
  public interface UnderLock {
    void check();
  }

  /**
   * Writes one published file of a hosted repository.
   *
   * <p>Immutable: the same bytes again are a no-op (a retried publish must not fail), different
   * bytes are a {@code 403}. Every Go client pins the hash of each version in go.sum, so a version
   * whose bytes changed would break every build that already used it.
   *
   * <p><b>Serialized per version.</b> The version's {@code go_module_version} row is created if
   * absent and then locked ({@code SELECT … FOR UPDATE}); {@code underLock} runs, and the file is
   * written, in that same transaction. A second publish of the same version waits for the lock and
   * then sees the first one's file, so a cross-file check such as "the zip's go.mod equals the .mod"
   * cannot be raced past. Expensive checks of the file itself belong before this call, not in
   * {@code underLock}: the lock is held while it runs.
   *
   * @param goModSha256 on a {@code zip}: the sha256 of its root go.mod, or null; else null
   * @return true when the file was new, false when the identical file was already stored
   * @throws GoException {@code 403} on different bytes for a stored file, or whatever {@code
   *     underLock} throws (nothing is written then)
   */
  @ActivateRequestContext
  public boolean publish(
      String repository, String modulePath, String version, String kind, String blobId,
      long sizeBytes, String goModSha256, UnderLock underLock) {
    ensureVersionRow(repository, modulePath, version);
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              versions
                  .lock(repository, modulePath, version)
                  .orElseThrow(
                      () ->
                          new GoException(
                              409, modulePath + "@" + version + " was removed during the publish"));
              Optional<StoredFile> existing = findFile(repository, modulePath, version, kind);
              if (existing.isPresent()) {
                if (existing.get().blobId().equals(blobId)) {
                  return false;
                }
                throw new GoException(
                    403,
                    "cannot publish over the existing ."
                        + kind
                        + " of "
                        + modulePath
                        + "@"
                        + version
                        + " — a published version is immutable; publish a new version");
              }
              underLock.check();
              files.store(
                  repository, modulePath, version, kind, blobId, sizeBytes, goModSha256,
                  Instant.now());
              return true;
            });
  }

  /** Creates the version's lock row unless it exists; a concurrent create is not an error. */
  private void ensureVersionRow(String repository, String modulePath, String version) {
    if (QuarkusTransaction.requiringNew()
        .call(() -> versions.findByIdOptional(
            new eu.wohlben.qits.artifacts.entity.GoModuleVersionId(
                repository, modulePath, version)).isPresent())) {
      return;
    }
    try {
      QuarkusTransaction.requiringNew()
          .run(() -> versions.create(repository, modulePath, version, Instant.now()));
    } catch (RuntimeException raced) {
      if (!isDuplicateKey(raced)) {
        throw raced;
      }
    }
  }

  /**
   * Deletes every file of one version. Package-private, reached through {@link
   * GoRegistryCollection} only. The blobs stay; whether they may go is the sweep's question.
   */
  @ActivateRequestContext
  @Transactional
  void collect(String repository, String modulePath, String version) {
    List<GoModuleFile> rows = files.listVersion(repository, modulePath, version);
    if (rows.isEmpty()) {
      throw new IllegalStateException(
          "no such go version "
              + modulePath
              + "@"
              + version
              + " to collect — the store moved since the plan was computed");
    }
    rows.forEach(files::delete);
    versions.deleteVersion(repository, modulePath, version);
  }

  // --- the pull-through cache -------------------------------------------------------------------

  /** Records a file the proxy just pulled through. Idempotent: a concurrent pull is not an error. */
  @ActivateRequestContext
  public void recordProxiedFile(
      String repository, String modulePath, String version, String kind, String blobId,
      long sizeBytes) {
    try {
      QuarkusTransaction.requiringNew()
          .run(
              () ->
                  files.store(
                      repository, modulePath, version, kind, blobId, sizeBytes, null,
                      Instant.now()));
    } catch (RuntimeException raced) {
      if (!isDuplicateKey(raced)) {
        throw raced;
      }
      LOG.debugf(
          "go proxy: %s@%s.%s in '%s' was recorded by a concurrent pull",
          modulePath, version, kind, repository);
    }
  }

  /**
   * Throws away a cached file that could not be served, so the request can pull it again. Returns
   * {@code 0} and removes nothing unless the repository is a {@code go-proxy}: a hosted file is
   * never deleted by a read.
   */
  @ActivateRequestContext
  @Transactional
  public long dropUnservableCachedFile(
      String repository, String modulePath, String version, String kind) {
    ArtifactRepository row = repository == null ? null : repositories.findById(repository);
    if (row == null || !GoProxyProfile.KEY.equals(row.type)) {
      return 0;
    }
    return files.deleteEveryRowAt(repository, modulePath, version, kind);
  }

  @ActivateRequestContext
  public Optional<CachedDocument> findProxyDocument(
      String repository, String modulePath, String name) {
    return documents
        .findOne(repository, modulePath, name)
        .map(row -> new CachedDocument(row.doc, row.etag, row.lastModified, row.fetchedAt));
  }

  /** Stores or replaces a cached document, verbatim. */
  @ActivateRequestContext
  @Transactional
  public void storeProxyDocument(
      String repository,
      String modulePath,
      String name,
      String doc,
      String etag,
      String lastModified,
      Instant fetchedAt) {
    GoProxyDocument row =
        documents.findOne(repository, modulePath, name).orElseGet(GoProxyDocument::new);
    boolean fresh = row.repository == null;
    row.repository = repository;
    row.modulePath = modulePath;
    row.name = name;
    row.doc = doc;
    row.etag = etag;
    row.lastModified = lastModified;
    row.fetchedAt = fetchedAt;
    if (fresh) {
      documents.persist(row);
    }
  }

  /** Marks a cached document revalidated without rewriting it — what upstream's {@code 304} means. */
  @ActivateRequestContext
  @Transactional
  public void touchProxyDocument(
      String repository, String modulePath, String name, String etag, String lastModified,
      Instant fetchedAt) {
    documents.update(
        "fetchedAt = ?1, etag = ?2, lastModified = ?3"
            + " where repository = ?4 and modulePath = ?5 and name = ?6",
        fetchedAt, etag, lastModified, repository, modulePath, name);
  }

  /** Evicts one cached file. Package-private; see {@link GoRegistryCollection}. */
  @ActivateRequestContext
  @Transactional
  void evictProxiedFile(String repository, String modulePath, String version, String kind) {
    String what = modulePath + "@" + version + "." + kind;
    requireProxy(repository, what);
    GoModuleFile row =
        files
            .findOne(repository, modulePath, version, kind)
            .orElseThrow(() -> new GoException(404, "no such cached file " + what + " to evict"));
    files.delete(row);
  }

  /** Evicts one cached document. Package-private; see {@link GoRegistryCollection}. */
  @ActivateRequestContext
  @Transactional
  void evictProxiedDocument(String repository, String modulePath, String name) {
    String what = modulePath + " " + name;
    requireProxy(repository, what);
    GoProxyDocument row =
        documents
            .findOne(repository, modulePath, name)
            .orElseThrow(() -> new GoException(404, "no cached " + what + " to evict"));
    documents.delete(row);
  }

  private void requireProxy(String repository, String what) {
    ArtifactRepository row = repository == null ? null : repositories.findById(repository);
    if (row == null || !GoProxyProfile.KEY.equals(row.type)) {
      throw new GoException(
          409,
          "refusing to evict "
              + what
              + " from '"
              + repository
              + "' — eviction is a cache operation, and this repository is "
              + (row == null ? "not registered" : RepositoryTypeProfile.wireNameOf(row.type)));
    }
  }

  /** A unique violation by SQLSTATE, as in {@code MavenRegistryService}. */
  private static boolean isDuplicateKey(Throwable thrown) {
    for (Throwable cause = thrown; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql
          && ("23505".equals(sql.getSQLState()) || "23000".equals(sql.getSQLState()))) {
        return true;
      }
      if (cause.getCause() == cause) {
        return false;
      }
    }
    return false;
  }
}
