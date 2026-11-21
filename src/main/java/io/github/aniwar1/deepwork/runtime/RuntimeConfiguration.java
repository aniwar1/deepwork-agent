package io.github.aniwar1.deepwork.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.DatabasePopulatorUtils;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;

@Configuration(proxyBeanMethods = false)
class RuntimeConfiguration {
    record Database(HikariDataSource pool) implements AutoCloseable {
        @Override
        public void close() {
            pool.close();
        }
    }

    @Bean
    Database researchDatabase(@Value("${deepwork.database-url}") String url) {
        HikariConfig settings = new HikariConfig();
        settings.setJdbcUrl(url);
        settings.setUsername("sa");
        settings.setMaximumPoolSize(8);
        settings.setPoolName("research-db");
        HikariDataSource pool = new HikariDataSource(settings);
        try {
            DatabasePopulatorUtils.execute(new ResourceDatabasePopulator(new ClassPathResource("runtime/schema.sql")), pool);
            return new Database(pool);
        } catch (RuntimeException startupFailure) {
            pool.close();
            throw startupFailure;
        }
    }

    @Bean
    ResearchStore researchStore(Database db, ObjectMapper json, @Value("${deepwork.lease}") Duration lease) {
        return new ResearchStore(new JdbcTemplate(db.pool()),
                new TransactionTemplate(new DataSourceTransactionManager(db.pool())), json, Clock.systemUTC(), lease);
    }

    @Bean
    ResearchBackend researchBackend(ObjectMapper json, @Value("${deepwork.backend}") String backend,
            @Value("${deepwork.access-token:}") String accessToken,
            @Value("${deepwork.model.base-url}") String modelUrl, @Value("${deepwork.model.name}") String model,
            @Value("${deepwork.model.api-key:}") String modelKey,
            @Value("${deepwork.search.base-url}") String searchUrl, @Value("${deepwork.search.api-key:}") String searchKey) {
        return switch (backend) {
            case "demo" -> new ResearchBackend.Demo();
            case "live" -> {
                if (accessToken.isBlank() || modelKey.isBlank() || searchKey.isBlank()) {
                    throw new IllegalArgumentException("Live research requires an access token, model API key and Tavily API key");
                }
                yield new LiveResearchBackend(client(modelUrl, modelKey), client(searchUrl, searchKey),
                        json, model);
            }
            default -> throw new IllegalArgumentException("Unsupported research backend");
        };
    }

    @Bean
    DocumentLibrary documentLibrary(Database db) {
        // 限制 OOXML 压缩包展开后的单个条目与条目数。
        org.apache.poi.openxml4j.util.ZipSecureFile.setMaxEntrySize(20L * 1024 * 1024);
        org.apache.poi.openxml4j.util.ZipSecureFile.setMaxFileCount(350);
        return new DocumentLibrary(new JdbcTemplate(db.pool()),
                new TransactionTemplate(new DataSourceTransactionManager(db.pool())), Clock.systemUTC());
    }

    @Bean
    WorkflowExecutor workflowExecutor(ResearchBackend backend, DocumentLibrary documents, ResearchStore store) {
        return new WorkflowExecutor(backend, documents, store, new SlideDeckRenderer());
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    ResearchWorker researchWorker(ResearchStore store, ResearchBackend backend, WorkflowExecutor workflow,
                                  @Value("${deepwork.workers}") int workers) {
        if (workers < 1 || workers > 4) {
            throw new IllegalArgumentException("Research workers must be between 1 and 4");
        }
        return new ResearchWorker(store, backend, workflow, workers);
    }

    private RestClient client(String baseUrl, String apiKey) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(http);
        requests.setReadTimeout(Duration.ofSeconds(30));
        return RestClient.builder().baseUrl(baseUrl).requestFactory(requests)
                .defaultHeaders(headers -> headers.setBearerAuth(apiKey)).build();
    }
}
