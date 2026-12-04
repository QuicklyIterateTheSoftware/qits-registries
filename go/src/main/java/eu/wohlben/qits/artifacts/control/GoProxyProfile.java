package eu.wohlben.qits.artifacts.control;

import eu.wohlben.qits.blobstore.entity.RepositoryTypeProfile;
import jakarta.enterprise.context.ApplicationScoped;

/**
 * A <b>pull-through cache</b> of an upstream Go module proxy (default {@code
 * https://proxy.golang.org}), served on the same routes as {@link GoModulesProfile}.
 *
 * <p>A separate type rather than a flag, the rule maven and npm follow: cached and published
 * content must not share a namespace, and a cache refuses a PUT by type ({@code 405}).
 *
 * <p>A version's {@code .info}, {@code .mod} and {@code .zip} are immutable, so they are cached
 * forever as ordinary {@code go_module_file} rows. {@code @v/list} and {@code @latest} change
 * upstream, so they are cached with a TTL in {@code go_proxy_document}. This type also passes
 * {@code /sumdb/sum.golang.org/...} through to the checksum database unchanged.
 */
@ApplicationScoped
public class GoProxyProfile implements RepositoryTypeProfile {

  public static final String KEY = "GO_PROXY";

  @Override
  public String key() {
    return KEY;
  }
}
