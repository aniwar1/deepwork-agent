package io.github.aniwar1.deepwork;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;

@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
public class DeepworkAgentApplication {
    public static void main(String[] args) {
        SpringApplication.run(DeepworkAgentApplication.class, args);
    }
}
