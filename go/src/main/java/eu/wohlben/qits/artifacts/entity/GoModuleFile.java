package eu.wohlben.qits.artifacts.entity;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * One file of one module version in one Go repository: its {@code .info}, {@code .mod} or {@code
 * .zip}.
 *
 * <p>One row per file rather than one per version, because the files arrive separately: a hosted
 * publish PUTs them one by one, and a proxy caches a {@code .mod} for every version the go command
 * reads during version selection while it fetches the {@code .zip} only for the versions it builds.
 * Each file is immutable, so each row is written once.
 *
 * <p>The bytes are an ordinary {@code BlobStore} blob and {@link #blobId} is its sha256, so module
 * zips dedupe with everything else. The module path and version are stored <b>decoded</b> (real
 * case); the wire's {@code !x} encoding never reaches a row.
 */
@Entity
@Table(name = "go_module_file")
@IdClass(GoModuleFileId.class)
public class GoModuleFile extends PanacheEntityBase {

  /** The three files a version has. */
  public static final String INFO = "info";

  public static final String MOD = "mod";
  public static final String ZIP = "zip";

  @Id public String repository;

  @Id
  @Column(name = "module_path", length = 1024)
  public String modulePath;

  @Id
  @Column(length = 255)
  public String version;

  /** {@link #INFO}, {@link #MOD} or {@link #ZIP}. */
  @Id
  @Column(length = 8)
  public String kind;

  @Column(name = "blob_id", nullable = false, length = 64)
  public String blobId;

  @Column(name = "size_bytes", nullable = false)
  public long sizeBytes;

  @Column(name = "created_at", nullable = false)
  public Instant createdAt;

  /**
   * On a {@code zip} row: the sha256 of the zip's root go.mod, or null when it has none. A {@code
   * mod} row's {@link #blobId} is the sha256 of its bytes, so "the zip's go.mod equals the .mod" is
   * a comparison of two columns — which is what lets a publish check it under the version lock
   * without reading a blob.
   */
  @Column(name = "go_mod_sha256", length = 64)
  public String goModSha256;

  /** When a GET last served this file, coalesced to once an hour; null means never read. */
  @Column(name = "accessed_at")
  public Instant accessedAt;
}
