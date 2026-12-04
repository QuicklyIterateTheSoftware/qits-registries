package eu.wohlben.qits.go;

/**
 * The route grammar for {@code /artifacts/go}, and the GOPROXY request grammar under it.
 *
 * <p>The route is {@code MavenPaths}'s: the repository row is the first segment, the rest is a loose
 * {@code (?<path>…)} tail, and {@link #parse} turns the tail into a request. A tail that is no
 * GOPROXY request is a 404 in the handler. Every regex group is named, for the vertx-web reason
 * {@code MavenPaths} gives.
 *
 * <p>The tail forms, after the GOPROXY protocol ({@code go help goproxy}):
 *
 * <ul>
 *   <li>{@code <module>/@v/list}
 *   <li>{@code <module>/@v/<version>.info}, {@code .mod}, {@code .zip}
 *   <li>{@code <module>/@latest}
 *   <li>{@code sumdb/<name>/<rest>} — the checksum database proxy. No module path can start with
 *       {@code sumdb/}, because a module's first element must hold a dot.
 * </ul>
 *
 * <p>Module and version stay <b>escaped</b> here; decoding them is the handler's, so that a bad
 * escape can answer 404 on a read and 400 on a publish.
 */
final class GoPaths {

  private GoPaths() {}

  /** The mount point, a literal like {@code /artifacts/maven}. */
  static final String BASE = "/artifacts/go";

  private static final String REPOSITORY = "(?<repository>[a-z0-9][a-z0-9._-]{0,63})";

  static final String ARTIFACT = route(REPOSITORY + "/(?<path>.+)");

  /** The same grammar under a second mount — see {@code MavenPaths.artifactRoute}. */
  static String artifactRoute(String mount) {
    return mount + "/" + REPOSITORY + "/(?<path>.+)";
  }

  private static String route(String suffix) {
    return BASE + "/" + suffix;
  }

  /** What a request asks for. */
  enum Kind {
    LIST,
    INFO,
    MOD,
    ZIP,
    LATEST,
    SUMDB
  }

  /**
   * One parsed tail. For {@link Kind#SUMDB}, {@code module} holds the database name and {@code
   * version} the rest of the path; otherwise both are the escaped wire forms ({@code version} is
   * null for {@link Kind#LIST} and {@link Kind#LATEST}).
   */
  record Request(Kind kind, String module, String version) {

    /** The file kind a row stores: {@code info}, {@code mod} or {@code zip}. */
    String fileKind() {
      return switch (kind) {
        case INFO -> "info";
        case MOD -> "mod";
        case ZIP -> "zip";
        default -> throw new IllegalStateException(kind + " is not a file");
      };
    }

    boolean isFile() {
      return kind == Kind.INFO || kind == Kind.MOD || kind == Kind.ZIP;
    }
  }

  /** The request a tail names, or null when it names none. */
  static Request parse(String path) {
    if (path == null || path.isEmpty()) {
      return null;
    }
    if (path.startsWith("sumdb/")) {
      String rest = path.substring("sumdb/".length());
      int slash = rest.indexOf('/');
      if (slash <= 0 || slash == rest.length() - 1) {
        return null;
      }
      return new Request(Kind.SUMDB, rest.substring(0, slash), rest.substring(slash + 1));
    }
    if (path.endsWith("/@latest")) {
      String module = path.substring(0, path.length() - "/@latest".length());
      return module.isEmpty() ? null : new Request(Kind.LATEST, module, null);
    }
    int at = path.lastIndexOf("/@v/");
    if (at <= 0) {
      return null;
    }
    String module = path.substring(0, at);
    String file = path.substring(at + "/@v/".length());
    if (file.equals("list")) {
      return new Request(Kind.LIST, module, null);
    }
    for (Kind kind : new Kind[] {Kind.INFO, Kind.MOD, Kind.ZIP}) {
      String suffix = "." + kind.name().toLowerCase(java.util.Locale.ROOT);
      if (file.endsWith(suffix) && file.length() > suffix.length()) {
        String version = file.substring(0, file.length() - suffix.length());
        return version.contains("/") ? null : new Request(kind, module, version);
      }
    }
    return null;
  }
}
