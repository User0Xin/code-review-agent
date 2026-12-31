package com.agent.codereviewagent.config;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiConfigTest {

    @Test
    void defaultsReadTimeoutToTenMinutesAndRejectsNonPositiveValues() {
        assertThat(AiConfig.DEFAULT_READ_TIMEOUT).isEqualTo(Duration.ofSeconds(600));
        assertThat(AiConfig.effectiveReadTimeout(null)).isEqualTo(Duration.ofSeconds(600));
        assertThat(AiConfig.effectiveReadTimeout(Duration.ZERO)).isEqualTo(Duration.ofSeconds(600));
        assertThat(AiConfig.effectiveReadTimeout(Duration.ofSeconds(-5))).isEqualTo(Duration.ofSeconds(600));
        assertThat(AiConfig.effectiveReadTimeout(Duration.ofMinutes(15))).isEqualTo(Duration.ofMinutes(15));
    }

    @Test
    void appliesConfiguredReadTimeoutAndSanitizesChatPayload() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            try {
                Thread.sleep(250);
            }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            byte[] response = requestBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (var out = exchange.getResponseBody()) {
                out.write(response);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions";
            AiConfig config = new AiConfig();

            RestClient.Builder shortBuilder = RestClient.builder();
            config.http11RestClientCustomizer(Duration.ofMillis(80)).customize(shortBuilder);
            RestClient shortClient = shortBuilder.build();
            assertThatThrownBy(() -> shortClient.post().uri(url)
                    .body("{\"model\":\"m\",\"stream\":false,\"temperature\":0.2,\"extra_body\":{}}")
                    .retrieve().body(String.class))
                    .isInstanceOf(RuntimeException.class);

            RestClient.Builder relaxedBuilder = RestClient.builder();
            config.http11RestClientCustomizer(Duration.ofSeconds(5)).customize(relaxedBuilder);
            String echoed = relaxedBuilder.build().post().uri(url)
                    .body("{\"model\":\"m\",\"stream\":false,\"temperature\":0.2,\"extra_body\":{}}")
                    .retrieve().body(String.class);
            assertThat(echoed).isEqualTo("{\"model\":\"m\"}");
        }
        finally {
            server.stop(0);
        }
    }
}
