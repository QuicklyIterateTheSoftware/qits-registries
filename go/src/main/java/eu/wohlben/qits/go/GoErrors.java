package eu.wohlben.qits.go;

import eu.wohlben.qits.blobstore.error.ArtifactsException;
import eu.wohlben.qits.artifacts.error.GoException;
import eu.wohlben.qits.blobstore.error.NotFoundException;
import eu.wohlben.qits.blobstore.error.PayloadTooLargeException;
import io.vertx.core.http.HttpHeaders;
import io.vertx.ext.web.RoutingContext;
import org.jboss.logging.Logger;

/**
 * The Go error envelope: a status and a short plain-text body, which the go command prints.
 *
 * <p>{@code MavenErrors}' shape: nothing calls {@code rc.fail()}, because Quarkus' error handler
 * answers HTML. An unexpected failure answers {@code 500} with its type and message on one line.
 */
final class GoErrors {

  private static final Logger LOG = Logger.getLogger(GoErrors.class);

  private GoErrors() {}

  /** How much of an unexpected failure a client is told: the type, its message, one line, clipped. */
  private static final int CAUSE_LIMIT = 400;

  /**
   * The one-line account of an unexpected throwable. Newlines are folded so the answer stays one
   * line in a resolver's output, and the whole thing is clipped so a driver that puts a query into
   * its message cannot make the body the size of the artifact.
   */
  private static String describe(Throwable thrown) {
    String message = thrown.getMessage();
    String line =
        thrown.getClass().getSimpleName()
            + (message == null || message.isBlank() ? "" : ": " + message.replaceAll("\\s+", " "));
    return line.length() <= CAUSE_LIMIT ? line : line.substring(0, CAUSE_LIMIT) + "…";
  }

  static void send(RoutingContext rc, int status, String message) {
    // A response may already be on its way: a client that hung up mid-deploy leaves nothing to
    // answer. Writing again throws IllegalStateException and buries the real cause.
    if (rc.response().ended() || rc.response().headWritten()) {
      return;
    }
    rc.response()
        .setStatusCode(status)
        .putHeader(HttpHeaders.CONTENT_TYPE, "text/plain; charset=utf-8")
        .end(message);
  }

  /**
   * The safety net at the edge of every handler. Prefer throwing a {@link GoException} with the
   * right status at the point the problem is understood — the translations below are for what
   * legitimately escapes {@code BlobStore}, which predates all of this and speaks its own
   * vocabulary.
   */
  static void fail(RoutingContext rc, String what, Throwable thrown) {
    switch (thrown) {
      case GoException e -> send(rc, e.statusCode(), e.getMessage());
      case PayloadTooLargeException e -> send(rc, 413, e.getMessage());
      case NotFoundException e -> send(rc, 404, e.getMessage());
      case ArtifactsException e -> {
        LOG.warnf(e, "go: %s", what);
        send(rc, e.statusCode(), e.getMessage());
      }
      default -> {
        LOG.errorf(thrown, "go: %s", what);
        send(rc, 500, "internal go repository error: " + describe(thrown));
      }
    }
  }
}
