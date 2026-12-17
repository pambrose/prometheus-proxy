package io.prometheus.agent;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;

// A MetricsSource in Java that writes the Prometheus text format and returns null for its content type, Java's way of
// naming none, which Kotlin can't write. MetricsSourceTest scrapes it.
final class NullContentTypeSource implements MetricsSource {
  private final String body;

  NullContentTypeSource(String body) {
    this.body = body;
  }

  @Override
  public String write(String accept, Set<String> names, OutputStream out) throws IOException {
    out.write(body.getBytes(StandardCharsets.UTF_8));
    return null;
  }
}
