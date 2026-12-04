package eu.wohlben.qits.artifacts.control;

import eu.wohlben.qits.blobstore.entity.RepositoryTypeProfile;
import jakarta.enterprise.context.ApplicationScoped;

/**
 * A <b>hosted</b> Go module repository, served at {@code /artifacts/go/<repository>} by {@code
 * eu.wohlben.qits.go}.
 *
 * <p>A protocol profile: a version arrives as separate PUTs of its {@code .mod}, {@code .zip} and
 * optional {@code .info} and goes straight to {@code BlobStore}. A version is visible once its
 * {@code .mod} and {@code .zip} are both stored. Every file is immutable: a re-PUT of identical
 * bytes is a no-op, different bytes are a {@code 403}, because go.sum pins every byte.
 */
@ApplicationScoped
public class GoModulesProfile implements RepositoryTypeProfile {

  public static final String KEY = "GO_MODULES";

  @Override
  public String key() {
    return KEY;
  }
}
