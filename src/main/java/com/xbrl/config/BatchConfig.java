package com.xbrl.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

/**
 * Spring Batch and H2 JdbcTemplate configuration.
 * <p>
 * Spring Batch automatically uses the primary DataSource (H2)
 * for its JobRepository — no extra config needed since H2
 * is the only DataSource bean registered.
 * <p>
 * DuckDB is NOT a DataSource bean — it's a JdbcTemplate only.
 * This means Spring Boot's auto-init, Spring Batch's JobRepository,
 * and transaction management all naturally use H2.
 */
@Configuration
public class BatchConfig {

    /**
     * JdbcTemplate for H2 relational layer.
     * Used for: FILING, PIPELINE_RUN, FACT_QUALITY,
     * all crosswalk tables, lifecycle tables.
     * Injected via @Qualifier("h2JdbcTemplate").
     */
    @Bean(name = "h2JdbcTemplate")
    public JdbcTemplate h2JdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }
}
