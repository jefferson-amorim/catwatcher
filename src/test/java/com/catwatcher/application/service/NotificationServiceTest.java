package com.catwatcher.application.service;

import com.catwatcher.domain.entity.Notification;
import com.catwatcher.domain.entity.PetEvent;
import com.catwatcher.domain.entity.PetEventType;
import com.catwatcher.domain.port.NotifierPort;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class NotificationServiceTest {

    /** Records what it receives; optionally fails or reports itself disabled. */
    static class FakeNotifier implements NotifierPort {
        final String name;
        final boolean enabled;
        final boolean fails;
        final List<Notification> sent = new ArrayList<>();

        FakeNotifier(String name, boolean enabled, boolean fails) {
            this.name = name;
            this.enabled = enabled;
            this.fails = fails;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public boolean isEnabled() {
            return enabled;
        }

        @Override
        public void send(Notification notification) {
            if (fails) {
                throw new IllegalStateException("channel down");
            }
            sent.add(notification);
        }
    }

    private static PetEvent event(PetEventType type, String snapshot) {
        return new PetEvent(type, "cam-03", null, List.of(7L), Instant.parse("2026-12-14T12:16:15Z"),
                snapshot, "LIKELY POOP");
    }

    private static NotificationService service(NotificationProperties props, NotifierPort... notifiers) {
        return new NotificationService(List.of(notifiers), props, Runnable::run);
    }

    @Test
    void defaultEventsNotifyAndCarryCameraNameAndImage() {
        FakeNotifier telegram = new FakeNotifier("telegram", true, false);
        NotificationService service = service(new NotificationProperties(null), telegram);

        service.publish(event(PetEventType.LITTER_BOX_ELIMINATION, "data/litterbox/cam-03/x-diff.jpg"),
                "Caixa de areia");

        assertThat(telegram.sent).singleElement().satisfies(n -> {
            assertThat(n.type()).isEqualTo(PetEventType.LITTER_BOX_ELIMINATION);
            assertThat(n.title()).isEqualTo("Litter box: result");
            assertThat(n.cameraName()).isEqualTo("Caixa de areia");
            assertThat(n.details()).isEqualTo("LIKELY POOP");
            assertThat(n.image()).isEqualTo(Path.of("data/litterbox/cam-03/x-diff.jpg"));
        });
    }

    @Test
    void informationalEventsDoNotNotifyByDefault() {
        FakeNotifier telegram = new FakeNotifier("telegram", true, false);
        NotificationService service = service(new NotificationProperties(null), telegram);

        service.publish(event(PetEventType.LITTER_BOX_VISIT, null), "Caixa de areia");
        service.publish(event(PetEventType.PET_ON_SURFACE, null), "Sala");

        assertThat(telegram.sent).isEmpty();
    }

    @Test
    void configuredEventsReplaceTheDefaults() {
        FakeNotifier telegram = new FakeNotifier("telegram", true, false);
        NotificationService service = service(
                new NotificationProperties(Set.of(PetEventType.LITTER_BOX_VISIT)), telegram);

        service.publish(event(PetEventType.LITTER_BOX_VISIT, null), "Caixa de areia");
        service.publish(event(PetEventType.FORBIDDEN_SURFACE, null), "Sala");

        assertThat(telegram.sent).extracting(Notification::type).containsExactly(PetEventType.LITTER_BOX_VISIT);
        assertThat(telegram.sent.getFirst().image()).isNull();
    }

    @Test
    void disabledChannelIsSkippedAndFailingChannelDoesNotStopOthers() {
        FakeNotifier disabled = new FakeNotifier("email", false, false);
        FakeNotifier broken = new FakeNotifier("broken", true, true);
        FakeNotifier telegram = new FakeNotifier("telegram", true, false);
        NotificationService service = service(new NotificationProperties(null), disabled, broken, telegram);

        service.publish(event(PetEventType.FORBIDDEN_SURFACE, null), "Sala");

        assertThat(service.channels()).containsExactly("broken", "telegram");
        assertThat(disabled.sent).isEmpty();
        assertThat(telegram.sent).hasSize(1);
        assertThat(service.sendTest()).containsExactly("broken");
    }
}
