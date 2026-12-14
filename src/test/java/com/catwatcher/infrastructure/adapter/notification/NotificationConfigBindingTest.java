package com.catwatcher.infrastructure.adapter.notification;

import com.catwatcher.application.service.NotificationProperties;
import com.catwatcher.domain.entity.PetEventType;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

/** The versioned example file binds to the properties the code reads. */
class NotificationConfigBindingTest {

    @Test
    void exampleFileBinds() throws IOException {
        StandardEnvironment env = new StandardEnvironment();
        new YamlPropertySourceLoader()
                .load("example", new FileSystemResource("config/notifications.example.yaml"))
                .forEach(env.getPropertySources()::addFirst);
        Binder binder = Binder.get(env);

        TelegramProperties telegram = binder.bind("catwatcher.notifications.telegram", TelegramProperties.class).get();
        NotificationProperties notifications = binder.bind("catwatcher.notifications", NotificationProperties.class).get();

        assertThat(telegram.botToken()).startsWith("123456789:");
        assertThat(telegram.chatId()).isEqualTo("123456789");
        assertThat(telegram.apiUrl()).isEqualTo(TelegramProperties.DEFAULT_API_URL);
        assertThat(notifications.events()).containsExactlyInAnyOrder(PetEventType.FORBIDDEN_SURFACE,
                PetEventType.LITTER_BOX_FREQUENCY, PetEventType.LITTER_BOX_ELIMINATION);
    }
}
