package eu.wohlben.qits.go;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An in-process upstream for the proxy suite: a GOPROXY and a checksum database in one server.
 *
 * <p>{@code StubMavenRepository}'s shape and reasons: no network in the suite, request counts are
 * what every caching claim rests on, and the server is anchored in a system property and driven
 * over HTTP because Quarkus loads test profiles in two classloaders.
 *
 * <p>Every hosted path answers 200 with its bytes and an {@code ETag}, and a conditional request
 * with that etag answers 304. A path given a status answers that status. Anything else is a 404.
 */
final class StubGoProxy {

  static final StubGoProxy INSTANCE = new StubGoProxy();

  private static final String ANCHOR = "qits.test.go-upstream-url";
  private static final String CONTROL = "/_control/";
  private static final ObjectMapper JSON = new ObjectMapper();

  private final String baseUrl;
  private final HttpClient http =
      HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

  private final Map<String, byte[]> files = new ConcurrentHashMap<>();
  private final Map<String, Integer> statuses = new ConcurrentHashMap<>();
  private final Map<String, AtomicInteger> requests = new ConcurrentHashMap<>();
  private final AtomicInteger conditional = new AtomicInteger();
  private volatile boolean reachable = true;

  private StubGoProxy() {
    String existing = System.getProperty(ANCHOR);
    if (existing != null) {
      baseUrl = existing;
      return;
    }
    HttpServer server;
    try {
      server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    } catch (Exception e) {
      throw new IllegalStateException("could not start the stub go proxy", e);
    }
    server.createContext("/", this::handle);
    server.start();
    baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    System.setProperty(ANCHOR, baseUrl);
  }

  /** The GOPROXY upstream. */
  String baseUrl() {
    return baseUrl;
  }

  /** The checksum database upstream: the same server, under {@code /sumdb-upstream}. */
  String sumdbUrl() {
    return baseUrl + "/sumdb-upstream";
  }

  void reset() {
    control("reset", Map.of(), new byte[0]);
  }

  void reachable(boolean value) {
    control("reachable", Map.of("X-Value", Boolean.toString(value)), new byte[0]);
  }

  /** Hosts bytes at a server path without the leading slash, e.g. {@code example.com/m/@v/list}. */
  void host(String path, byte[] content) {
    control("host", Map.of("X-Path", path), content);
  }

  void host(String path, String content) {
    host(path, content.getBytes(StandardCharsets.UTF_8));
  }

  /** Makes a path answer a bare status, e.g. 410. */
  void status(String path, int status) {
    control("status", Map.of("X-Path", path, "X-Value", Integer.toString(status)), new byte[0]);
  }

  /** How many requests reached one path. */
  int requests(String path) {
    return counters().path("requests").path(path).asInt();
  }

  /** How many requests reached any path. */
  int totalRequests() {
    int total = 0;
    var requests = counters().path("requests");
    for (var value : requests) {
      total += value.asInt();
    }
    return total;
  }

  /** How many requests carried If-None-Match. */
  int conditionalRequests() {
    return counters().path("conditional").asInt();
  }

  private void handle(HttpExchange exchange) throws java.io.IOException {
    String path = exchange.getRequestURI().getRawPath();
    if (path.startsWith(CONTROL)) {
      handleControl(exchange, path.substring(CONTROL.length()));
      return;
    }
    if (!reachable) {
      exchange.close();
      return;
    }
    String resource = path.substring(1);
    requests.computeIfAbsent(resource, ignored -> new AtomicInteger()).incrementAndGet();
    Integer status = statuses.get(resource);
    if (status != null) {
      respond(exchange, status, ("status " + status + " for " + resource).getBytes(StandardCharsets.UTF_8));
      return;
    }
    byte[] content = files.get(resource);
    if (content == null) {
      respond(exchange, 404, ("not found: " + resource).getBytes(StandardCharsets.UTF_8));
      return;
    }
    String etag = "\"" + Integer.toHexString(java.util.Arrays.hashCode(content)) + "\"";
    String validator = exchange.getRequestHeaders().getFirst("If-None-Match");
    if (validator != null) {
      conditional.incrementAndGet();
      if (validator.equals(etag)) {
        exchange.getResponseHeaders().add("ETag", etag);
        exchange.sendResponseHeaders(304, -1);
        exchange.close();
        return;
      }
    }
    exchange.getResponseHeaders().add("ETag", etag);
    exchange.getResponseHeaders().add("Content-Type", "application/octet-stream");
    exchange.getResponseHeaders().add("Cache-Control", "public, max-age=60");
    respond(exchange, 200, content);
  }

  private void handleControl(HttpExchange exchange, String command) throws java.io.IOException {
    byte[] body = exchange.getRequestBody().readAllBytes();
    switch (command) {
      case "reset" -> {
        files.clear();
        statuses.clear();
        requests.clear();
        conditional.set(0);
        reachable = true;
        respond(exchange, 200, new byte[0]);
      }
      case "reachable" -> {
        reachable = Boolean.parseBoolean(exchange.getRequestHeaders().getFirst("X-Value"));
        respond(exchange, 200, new byte[0]);
      }
      case "host" -> {
        files.put(exchange.getRequestHeaders().getFirst("X-Path"), body);
        respond(exchange, 200, new byte[0]);
      }
      case "status" -> {
        statuses.put(
            exchange.getRequestHeaders().getFirst("X-Path"),
            Integer.parseInt(exchange.getRequestHeaders().getFirst("X-Value")));
        respond(exchange, 200, new byte[0]);
      }
      case "counters" -> {
        Map<String, Integer> counts = new java.util.HashMap<>();
        requests.forEach((key, value) -> counts.put(key, value.get()));
        respond(
            exchange,
            200,
            JSON.writeValueAsBytes(Map.of("requests", counts, "conditional", conditional.get())));
      }
      default -> respond(exchange, 404, new byte[0]);
    }
  }

  private com.fasterxml.jackson.databind.JsonNode counters() {
    try {
      return JSON.readTree(
          http.send(
                  HttpRequest.newBuilder(URI.create(baseUrl + CONTROL + "counters")).GET().build(),
                  HttpResponse.BodyHandlers.ofString())
              .body());
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private void control(String command, Map<String, String> headers, byte[] body) {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create(baseUrl + CONTROL + command))
            .POST(HttpRequest.BodyPublishers.ofByteArray(body));
    headers.forEach(request::header);
    try {
      int status = http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
      if (status != 200) {
        throw new IllegalStateException("stub control " + command + " answered " + status);
      }
    } catch (Exception e) {
      throw new IllegalStateException("stub control " + command + " failed", e);
    }
  }

  private static void respond(HttpExchange exchange, int status, byte[] body)
      throws java.io.IOException {
    exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
    if (body.length > 0) {
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(body);
      }
    }
    exchange.close();
  }
}
