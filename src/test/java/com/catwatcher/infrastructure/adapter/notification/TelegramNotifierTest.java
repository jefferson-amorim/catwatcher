package com.catwatcher.infrastructure.adapter.notification;

import com.catwatcher.domain.entity.Notification;
import com.catwatcher.domain.entity.PetEventType;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Talks to a local fake of the Bot API: no network, no real token. */
class TelegramNotifierTest {

    private static final String TOKEN = "123:SECRET-TOKEN";

    record Received(String path, String contentType, byte[] body) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    private HttpServer server;
    private final List<Received> received = new CopyOnWriteArrayList<>();
    /** Status/body the fake answers with, in order; the last one repeats. */
    private volatile List<String[]> answers = List.<String[]>of(new String[]{"200", "{\"ok\":true}"});
    private final AtomicInteger calls = new AtomicInteger();

    @TempDir
    Path tmp;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            received.add(new Received(exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Content-Type"),
                    exchange.getRequestBody().readAllBytes()));
            String[] answer = answers.get(Math.min(calls.getAndIncrement(), answers.size() - 1));
            byte[] body = answer[1].getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(Integer.parseInt(answer[0]), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private TelegramNotifier notifier() {
        return new TelegramNotifier(new TelegramProperties(TOKEN, "-100777",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/"));
    }

    private static Notification notification(Path image) {
        return new Notification(PetEventType.LITTER_BOX_ELIMINATION, "Litter box: result", "cam-03", "Caixa de areia",
                Instant.parse("2026-12-14T12:16:15Z"), "LIKELY POOP - 1 exposed floor", image);
    }

    @Test
    void enabledOnlyWithTokenAndChatId() {
        assertThat(notifier().isEnabled()).isTrue();
        assertThat(new TelegramNotifier(new TelegramProperties("", "1", null)).isEnabled()).isFalse();
        assertThat(new TelegramNotifier(new TelegramProperties(TOKEN, null, null)).isEnabled()).isFalse();
    }

    @Test
    void sendsPhotoWithCaptionAsMultipart() throws IOException {
        byte[] jpeg = {(byte) 0xFF, (byte) 0xD8, 1, 2, 3, (byte) 0xFF, (byte) 0xD9};
        Path image = Files.write(tmp.resolve("20261214-091302-diff.jpg"), jpeg);

        notifier().send(notification(image));

        assertThat(received).singleElement().satisfies(r -> {
            assertThat(r.path()).isEqualTo("/bot" + TOKEN + "/sendPhoto");
            assertThat(r.contentType()).startsWith("multipart/form-data; boundary=");
            assertThat(r.text())
                    .contains("name=\"chat_id\"\r\n\r\n-100777\r\n")
                    .contains("name=\"caption\"\r\n\r\n🐾 Litter box: result\nCaixa de areia · ")
                    .contains("LIKELY POOP - 1 exposed floor")
                    .contains("name=\"photo\"; filename=\"20261214-091302-diff.jpg\"\r\nContent-Type: image/jpeg");
            assertThat(indexOf(r.body(), jpeg)).isPositive();
        });
    }

    @Test
    void sendsTextWhenThereIsNoImageOrTheFileIsGone() {
        notifier().send(notification(null));
        notifier().send(notification(tmp.resolve("deleted.jpg")));

        assertThat(received).hasSize(2).allSatisfy(r -> {
            assertThat(r.path()).isEqualTo("/bot" + TOKEN + "/sendMessage");
            assertThat(r.contentType()).isEqualTo("application/x-www-form-urlencoded");
            assertThat(r.text()).startsWith("chat_id=-100777&text=");
        });
    }

    @Test
    void clientErrorFailsAtOnceWithTelegramsReasonAndNoToken() {
        answers = List.<String[]>of(new String[]{"400",
                "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: chat not found\"}"});

        assertThatThrownBy(() -> notifier().send(notification(null)))
                .hasMessageContaining("chat not found")
                .hasMessageNotContaining("SECRET-TOKEN");
        assertThat(received).hasSize(1);
    }

    @Test
    void rateLimitIsRetriedAfterTheTimeTelegramAsks() {
        answers = List.of(
                new String[]{"429", "{\"ok\":false,\"description\":\"Too Many Requests\",\"parameters\":{\"retry_after\":0}}"},
                new String[]{"200", "{\"ok\":true}"});

        notifier().send(notification(null));

        assertThat(received).hasSize(2);
    }

    @Test
    void longDetailsAreCutToTheCaptionLimit() throws IOException {
        Path image = Files.write(tmp.resolve("a.jpg"), new byte[]{1});
        Notification longOne = new Notification(PetEventType.FORBIDDEN_SURFACE, "Alert", "cam-02", "Sala",
                Instant.now(), "x".repeat(5000), image);

        notifier().send(longOne);

        String body = received.getFirst().text();
        String caption = body.substring(body.indexOf("name=\"caption\"\r\n\r\n") + 18);
        caption = caption.substring(0, caption.indexOf("\r\n--"));
        assertThat(caption.length()).isEqualTo(1024);
        assertThat(caption).endsWith("…");
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }
}
