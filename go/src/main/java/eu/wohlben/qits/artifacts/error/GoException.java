package eu.wohlben.qits.artifacts.error;

import eu.wohlben.qits.blobstore.error.ArtifactsException;

/**
 * A Go module proxy error, carrying the status the wire answers with.
 *
 * <p>The go command reads the status and prints the body, so the status is the code and the message
 * is plain text, as for {@link MavenException}. {@code 404} and {@code 410} both mean "not here",
 * which lets the go command try the next proxy in a GOPROXY list. {@code GoErrors} renders these on
 * the raw Vert.x routes.
 */
public class GoException extends ArtifactsException {

  public GoException(int statusCode, String message) {
    super(statusCode, message);
  }
}
