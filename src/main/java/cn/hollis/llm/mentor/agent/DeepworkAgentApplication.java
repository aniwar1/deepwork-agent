package cn.hollis.llm.mentor.agent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;

@SpringBootApplication(scanBasePackages = "cn.hollis.llm.mentor.agent.runtime")
@Import(DeepworkAgentApplication.FullCapabilities.class)
public class DeepworkAgentApplication {
    public static void main(String[] args) {
        SpringApplication.run(DeepworkAgentApplication.class, args);
    }

    @Configuration(proxyBeanMethods = false)
    @Profile("full")
    @ComponentScan(basePackages = "cn.hollis.llm.mentor.agent", excludeFilters = {
            @ComponentScan.Filter(type = FilterType.REGEX, pattern = "cn\\.hollis\\.llm\\.mentor\\.agent\\.runtime\\..*"),
            @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = DeepworkAgentApplication.class)
    })
    static class FullCapabilities {}
}
