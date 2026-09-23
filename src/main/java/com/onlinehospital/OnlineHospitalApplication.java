package com.onlinehospital;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class OnlineHospitalApplication {

    public static void main(String[] args) {
        SpringApplication.run(OnlineHospitalApplication.class, args);
    }
}
