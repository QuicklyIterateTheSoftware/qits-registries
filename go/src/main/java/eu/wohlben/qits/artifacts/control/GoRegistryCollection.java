package eu.wohlben.qits.artifacts.control;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * The Go repository's collection door, as narrow as {@code MavenRegistryCollection}: the removal
 * methods on {@link GoRegistryService} stay package-private, and a consuming service's gc reaches
 * them only through here.
 */
@ApplicationScoped
public class GoRegistryCollection {

  @Inject GoRegistryService go;

  /**
   * Deletes every file of one published version of a {@code go-modules} repository. A whole version
   * at once, because a version with a {@code .mod} and no {@code .zip} is not servable.
   *
   * @throws IllegalStateException no such version — the store moved since the plan was computed
   */
  public void collect(String repository, String modulePath, String version) {
    go.collect(repository, modulePath, version);
  }

  /** Evicts one cached file of a {@code go-proxy} repository. Refuses any other type. */
  public void evictProxiedFile(String repository, String modulePath, String version, String kind) {
    go.evictProxiedFile(repository, modulePath, version, kind);
  }

  /** Evicts one cached {@code @v/list} or {@code @latest}. Same door, same type check. */
  public void evictProxiedDocument(String repository, String modulePath, String name) {
    go.evictProxiedDocument(repository, modulePath, name);
  }
}
