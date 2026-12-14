package com.catwatcher.infrastructure.adapter.notification;

import com.catwatcher.domain.entity.Notification;
import com.catwatcher.domain.port.NotifierPort;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * Sends notifications to a Telegram chat through the Bot API: {@code sendPhoto}
 * with the event image and the text as caption, or {@code sendMessage} when
 * there is no image.
 *
 * Setup: create a bot with @BotFather (gives the token), send any message to
 * it, then read your chat id at {@code https://api.telegram.org/bot<token>/getUpdates}.
 *
 * The token is part of every request URL, so error messages are scrubbed of
 * it before they reach the logs.
 */
@Component
public class TelegramNotifier implements NotifierPort {

    /** Telegram limits: caption of a photo and text of a message. */
    private static final int CAPTION_LIMIT = 1024;
    private static final int MESSAGE_LIMIT = 4096;
    private static final int MAX_ATTEMPTS = 3;
    private static final Duration MAX_RETRY_WAIT = Duration.ofSeconds(30);
    private static final DateTimeFormatter WHEN =
            DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss").withZone(ZoneId.systemDefault());

    private final TelegramProperties properties;
    private final HttpClient http;
    private final JsonMapper json = JsonMapper.builder().build();

    public TelegramNotifier(TelegramProperties properties) {
        this.properties = properties;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    @Override
    public String name() {
        return "telegram";
    }

    @Override
    public boolean isEnabled() {
        return notBlank(properties.botToken()) && notBlank(properties.chatId());
    }

    @Override
    public void send(Notification notification) {
        String text = format(notification);
        if (notification.image() != null && Files.isRegularFile(notification.image())) {
            byte[] photo;
            try {
                photo = Files.readAllBytes(notification.image());
            } catch (IOException e) {
                throw new IllegalStateException("could not read the image " + notification.image(), e);
            }
            sendPhoto(truncate(text, CAPTION_LIMIT), photo, notification.image().getFileName().toString());
        } else {
            sendMessage(truncate(text, MESSAGE_LIMIT));
        }
    }

    /** Plain text (no parse_mode): event details have characters Markdown/HTML would choke on. */
    static String format(Notification n) {
        return "%s %s%n%s · %s%n%n%s".formatted(
                icon(n), n.title(), n.cameraName(), WHEN.format(n.timestamp()),
                n.details() == null ? "" : n.details()).strip();
    }

    private static String icon(Notification n) {
        if (n.type() == null) {
            return "🔔";
        }
        return switch (n.type()) {
            case FORBIDDEN_SURFACE -> "🚨";
            case LITTER_BOX_FREQUENCY -> "⚠️";
            case LITTER_BOX_ELIMINATION -> "🐾";
            case LITTER_BOX_VISIT -> "🐈";
            case PET_ON_SURFACE -> "🛋️";
        };
    }

    private void sendMessage(String text) {
        String form = "chat_id=" + URLEncoder.encode(properties.chatId(), StandardCharsets.UTF_8)
                + "&text=" + URLEncoder.encode(text, StandardCharsets.UTF_8);
        call("sendMessage", "application/x-www-form-urlencoded", form.getBytes(StandardCharsets.UTF_8));
    }

    private void sendPhoto(String caption, byte[] photo, String fileName) {
        String boundary = "catwatcher-" + UUID.randomUUID();
        ByteArrayOutputStream body = new ByteArrayOutputStream(photo.length + 1024);
        writePart(body, boundary, "chat_id", null, null, properties.chatId().getBytes(StandardCharsets.UTF_8));
        writePart(body, boundary, "caption", null, null, caption.getBytes(StandardCharsets.UTF_8));
        writePart(body, boundary, "photo", fileName, "image/jpeg", photo);
        body.writeBytes(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        call("sendPhoto", "multipart/form-data; boundary=" + boundary, body.toByteArray());
    }

    private static void writePart(ByteArrayOutputStream out, String boundary, String name,
                                  String fileName, String contentType, byte[] content) {
        StringBuilder header = new StringBuilder("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"").append(name).append('"');
        if (fileName != null) {
            header.append("; filename=\"").append(fileName.replace("\"", "")).append('"');
        }
        header.append("\r\n");
        if (contentType != null) {
            header.append("Content-Type: ").append(contentType).append("\r\n");
        }
        header.append("\r\n");
        out.writeBytes(header.toString().getBytes(StandardCharsets.UTF_8));
        out.writeBytes(content);
        out.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    /**
     * POSTs to the Bot API. Retries on network errors, 429 (honoring
     * retry_after) and 5xx; any other answer is final.
     */
    private void call(String method, String contentType, byte[] body) {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(properties.apiUrl() + "/bot" + properties.botToken() + "/" + method))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        String lastError = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            Duration wait = Duration.ofSeconds(2L * attempt);
            try {
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    return;
                }
                JsonNode answer = parse(response.body());
                lastError = "Telegram %s answered %d: %s".formatted(method, response.statusCode(),
                        answer == null ? "(no body)" : answer.path("description").asString("(no description)"));
                if (response.statusCode() != 429 && response.statusCode() < 500) {
                    throw new IllegalStateException(scrub(lastError));
                }
                if (answer != null && answer.path("parameters").has("retry_after")) {
                    wait = Duration.ofSeconds(answer.path("parameters").path("retry_after").asLong());
                }
            } catch (IOException e) {
                lastError = "Telegram %s failed: %s".formatted(method, e.getClass().getSimpleName()
                        + (e.getMessage() == null ? "" : " " + e.getMessage()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while sending to Telegram");
            }
            if (attempt < MAX_ATTEMPTS) {
                sleep(wait.compareTo(MAX_RETRY_WAIT) > 0 ? MAX_RETRY_WAIT : wait);
            }
        }
        throw new IllegalStateException(scrub(lastError) + " (after " + MAX_ATTEMPTS + " attempts)");
    }

    private JsonNode parse(String body) {
        try {
            return body == null || body.isBlank() ? null : json.readTree(body);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private String scrub(String message) {
        return message == null || !notBlank(properties.botToken())
                ? message
                : message.replace(properties.botToken(), "***");
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while sending to Telegram");
        }
    }

    private static String truncate(String text, int limit) {
        return text.length() <= limit ? text : text.substring(0, limit - 1) + "…";
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
