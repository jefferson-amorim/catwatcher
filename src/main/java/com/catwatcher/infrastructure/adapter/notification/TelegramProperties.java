package com.catwatcher.infrastructure.adapter.notification;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code catwatcher.notifications.telegram.*}. The bot token is a password:
 * keep it in config/notifications.yaml (out of git) or in the environment
 * variable CATWATCHER_NOTIFICATIONS_TELEGRAM_BOT_TOKEN, never in
 * application.yml.
 */
@ConfigurationProperties("catwatcher.notifications.telegram")
public record TelegramProperties(String botToken, String chatId, String apiUrl) {

    public static final String DEFAULT_API_URL = "https://api.telegram.org";

    public TelegramProperties {
        apiUrl = apiUrl == null || apiUrl.isBlank() ? DEFAULT_API_URL : apiUrl.replaceAll("/+$", "");
    }
}
