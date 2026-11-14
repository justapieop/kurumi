package dev.justapie.kurumi.bootstrap;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(scanBasePackages = {
        "dev.justapie.kurumi.bootstrap",
        "dev.justapie.kurumi.infrastructure"
})
public class Main {
    static void main(String[] args) {
        SpringApplication.run(Main.class, args);
    }
}
