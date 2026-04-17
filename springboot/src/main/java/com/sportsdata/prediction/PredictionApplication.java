package com.sportsdata.prediction;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class PredictionApplication {
    public static void main(String[] args) {
        SpringApplication.run(PredictionApplication.class, args);
    }
}
