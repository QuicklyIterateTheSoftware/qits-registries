package eu.wohlben.qits.artifacts.entity;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.time.Instant;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * The Go proxy's cached {@code @v/list} or {@code @latest} for one module.
 *
 * <p>{@code MavenProxyMetadata}'s pattern: these two documents change upstream when a new version
 * is tagged, so they are cached with a TTL ({@code qits.artifacts.go.proxy.document-ttl}) and
 * revalidated with {@link #etag}/{@link #lastModified}. When upstream cannot be reached the stale
 * copy is served, so a build keeps resolving through an outage.
 */
@Entity
@Table(name = "go_proxy_document")
@IdClass(GoProxyDocumentId.class)
public class GoProxyDocument extends PanacheEntityBase {

  /** The two documents. */
  public static final String LIST = "list";

  public static final String LATEST = "latest";

  @Id public String repository;

  @Id
  @Column(name = "module_path", length = 1024)
  public String modulePath;

  /** {@link #LIST} or {@link #LATEST}. */
  @Id
  @Column(length = 8)
  public String name;

  /** Upstream's body verbatim. Not {@code @Lob}: see {@code MavenProxyMetadata.doc}. */
  @JdbcTypeCode(SqlTypes.LONGVARCHAR)
  @Column(nullable = false)
  public String doc;

  public String etag;

  @Column(name = "last_modified")
  public String lastModified;

  @Column(name = "fetched_at", nullable = false)
  public Instant fetchedAt;
}
