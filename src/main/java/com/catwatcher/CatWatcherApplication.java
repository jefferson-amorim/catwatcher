package com.catwatcher;

import com.catwatcher.application.service.CameraOrchestrator;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
@ConfigurationPropertiesScan
public class CatWatcherApplication {

    public static void main(String[] args) {
        SpringApplication.run(CatWatcherApplication.class, args);
    }

    @Bean
    public ApplicationListener<ApplicationReadyEvent> startCameras(CameraOrchestrator orchestrator) {
        return event -> orchestrator.start();
    }
}
