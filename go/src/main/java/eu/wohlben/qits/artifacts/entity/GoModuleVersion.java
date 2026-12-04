package eu.wohlben.qits.artifacts.entity;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * One module version a hosted repository has started to publish: the row every publish of that
 * version locks.
 *
 * <p>A version's files arrive as separate PUTs, and the {@code .zip}'s go.mod must equal the
 * {@code .mod}. That check reads the other file, so two PUTs that run at the same time could each
 * miss the other and both land. Each publish therefore takes {@code SELECT … FOR UPDATE} on this
 * row, checks against the other file and writes its own inside that one transaction: the second
 * publish waits, then sees the first. One row per version, so publishes of different versions never
 * wait on each other.
 */
@Entity
@Table(name = "go_module_version")
@IdClass(GoModuleVersionId.class)
public class GoModuleVersion extends PanacheEntityBase {

  @Id public String repository;

  @Id
  @Column(name = "module_path", length = 1024)
  public String modulePath;

  @Id
  @Column(length = 255)
  public String version;

  @Column(name = "created_at", nullable = false)
  public Instant createdAt;
}
