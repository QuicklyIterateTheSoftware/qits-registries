package eu.wohlben.qits.go;

import eu.wohlben.qits.artifacts.control.GoModulePath;
import eu.wohlben.qits.artifacts.control.GoVersion;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * What the Go wire may send upstream, and how its URL is built.
 *
 * <p>Two request parts come from the client and reach upstream: a version query ({@code
 * <module>/@v/<query>.info}) and the checksum database path ({@code sumdb/<name>/<rest>}). Both are
 * checked against what the protocol allows before anything leaves, and every upstream URL is built
 * segment by segment with percent-encoding and then checked to stay under the configured base. So
 * no client input can change the upstream host, climb out of the base path, or add a query.
 */
final class GoUpstreamPaths {

  private GoUpstreamPaths() {}

  /** A version query on the wire: Go's query characters plus the {@code !} of case encoding. */
  private static final Pattern QUERY = Pattern.compile("[A-Za-z0-9._+~!-]{1,255}");

  /** {@code tile/<H>/<L>/<K>[.p/<W>]}, and the data tiles with {@code data} as {@code <L>}. */
  private static final Pattern TILE =
      Pattern.compile("tile/[0-9]{1,2}/(?:data|[0-9]{1,2})/(?:x[0-9]{3}/)*[0-9]{3}(?:\\.p/[0-9]{1,3})?");

  /**
   * Whether an escaped version query may be sent upstream: the allowed characters, no {@code ..},
   * a valid case escape, and no leading dot or dash.
   */
  static boolean isValidQuery(String escaped) {
    return escaped != null
        && QUERY.matcher(escaped).matches()
        && !escaped.contains("..")
        && !escaped.startsWith(".")
        && !escaped.startsWith("-")
        && GoModulePath.unescape(escaped) != null;
  }

  /**
   * Whether a checksum database path (after {@code sumdb/<name>/}) is one the protocol defines:
   * {@code latest}, {@code lookup/<escaped module>@<escaped canonical version>}, or a tile.
   * {@code supported} is answered locally and never forwarded.
   */
  static boolean isSumdbPath(String rest) {
    if (rest == null) {
      return false;
    }
    if (rest.equals("latest")) {
      return true;
    }
    if (rest.startsWith("lookup/")) {
      String target = rest.substring("lookup/".length());
      int at = target.lastIndexOf('@');
      if (at <= 0) {
        return false;
      }
      String module = GoModulePath.unescape(target.substring(0, at));
      String version = GoModulePath.unescape(target.substring(at + 1));
      return module != null
          && GoModulePath.check(module) == null
          && GoVersion.parse(version) != null;
    }
    return TILE.matcher(rest).matches();
  }

  /**
   * {@code base + "/" + path}, with each segment of {@code path} percent-encoded, and refused unless
   * the result keeps the base's scheme, host and port, has no query or fragment, and stays under the
   * base path.
   *
   * @throws IllegalArgumentException when the result would leave the base
   */
  static URI under(String base, String path) {
    String trimmed = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    URI root = URI.create(trimmed);
    StringBuilder encoded = new StringBuilder(trimmed);
    for (String segment : path.split("/", -1)) {
      if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
        throw new IllegalArgumentException("refusing an upstream path with '" + segment + "'");
      }
      encoded.append('/').append(encodeSegment(segment));
    }
    URI uri = URI.create(encoded.toString()).normalize();
    String rootPath = root.getRawPath() == null ? "" : root.getRawPath();
    if (!equalsIgnoreCase(uri.getScheme(), root.getScheme())
        || !equalsIgnoreCase(uri.getHost(), root.getHost())
        || uri.getPort() != root.getPort()
        || uri.getRawQuery() != null
        || uri.getRawFragment() != null
        || uri.getRawPath() == null
        || !uri.getRawPath().startsWith(rootPath + "/")) {
      throw new IllegalArgumentException("refusing an upstream URL outside " + trimmed);
    }
    return uri;
  }

  /** Percent-encodes everything but RFC 3986 unreserved characters and {@code ! + @}. */
  static String encodeSegment(String segment) {
    StringBuilder out = new StringBuilder(segment.length());
    for (byte b : segment.getBytes(StandardCharsets.UTF_8)) {
      int c = b & 0xFF;
      boolean keep =
          c >= 'a' && c <= 'z'
              || c >= 'A' && c <= 'Z'
              || c >= '0' && c <= '9'
              || "-._~!+@".indexOf(c) >= 0;
      if (keep) {
        out.append((char) c);
      } else {
        out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
            .append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
      }
    }
    return out.toString();
  }

  private static boolean equalsIgnoreCase(String a, String b) {
    return a == null ? b == null : a.equalsIgnoreCase(b);
  }
}
