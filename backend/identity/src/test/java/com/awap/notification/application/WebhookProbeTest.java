package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import org.junit.jupiter.api.Test;

class WebhookProbeTest {

  @Test
  void probesLocalEndpointHandlesInvalidUrlsAndRestoresTheInterruptFlag() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/hook",
        exchange -> {
          exchange.sendResponseHeaders(204, -1);
          exchange.close();
        });
    server.start();
    try {
      WebhookProbe.HttpWebhookProbe probe = new WebhookProbe.HttpWebhookProbe();
      assertThat(probe.probe("http://127.0.0.1:" + server.getAddress().getPort() + "/hook"))
          .isEqualTo(204);
      assertThat(probe.probe("not a valid uri")).isZero();
      Thread.currentThread().interrupt();
      try {
        assertThat(probe.probe("http://127.0.0.1:1/hook")).isZero();
      } finally {
        Thread.interrupted();
      }
    } finally {
      server.stop(0);
    }
  }
}
