package com.karyakina.schedule;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class ScheduleApplication {
    @org.springframework.context.annotation.Bean
    public java.time.Clock applicationClock() { return java.time.Clock.systemDefaultZone(); }

    public static void main(String[] args) {
        SpringApplication.run(ScheduleApplication.class, args);
    }
}
