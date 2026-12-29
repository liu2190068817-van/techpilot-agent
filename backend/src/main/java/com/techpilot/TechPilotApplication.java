package com.techpilot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class TechPilotApplication {

    public static void main(String[] args) {
        SpringApplication.run(TechPilotApplication.class, args);
    }
}
