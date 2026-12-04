package com.example.discord.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.type;

import com.example.discord.DiscordApplication;
import com.example.discord.permission.AuthorizationProjectionStore;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.aop.framework.Advised;
import org.springframework.boot.autoconfigure.condition.ConditionEvaluationReport;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@EnabledIfEnvironmentVariable(named = "DISCORD_RUN_POSTGRES_TESTS", matches = "true")
@Testcontainers
class PostgresPoolIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17");

    @Test
    void postgresProfileWiresAndClosesActivePool() throws Exception {
        try (var disabled = new AnnotationConfigApplicationContext()) {
            disabled.register(PostgresPersistenceConfiguration.class);
            disabled.refresh();
            assertThat(disabled.getBeansOfType(HikariDataSource.class)).isEmpty();
        }
        var context = postgresContext();
        context.refresh();
        var pool = context.getBean(HikariDataSource.class);
        try {
            var jdbc = context.getBean(JdbcTemplate.class);
            assertThat(jdbc.getDataSource()).isSameAs(pool);
            assertThat(context.getBean(DataSourceTransactionManager.class).getDataSource()).isSameAs(pool);
            assertThat(context.getBean(Flyway.class).getConfiguration().getDataSource()).isSameAs(pool);
            assertThat(context.getBean(Flyway.class).info().current()).isNotNull();
            int pid = jdbc.queryForObject("select pg_backend_pid()", Integer.class);
            assertThat(jdbc.queryForObject("select pg_backend_pid()", Integer.class)).isEqualTo(pid);
            pool.setConnectionTimeout(250);
            try (var held = pool.getConnection()) {
                assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(1);
                assertThatThrownBy(pool::getConnection).isInstanceOf(SQLException.class);
            }
            assertThat(jdbc.queryForObject("select pg_backend_pid()", Integer.class)).isEqualTo(pid);
        } finally {
            context.close();
        }
        assertThat(pool.isClosed()).isTrue();
    }

    @Test
    void bootTransactionRollsBackJdbcTemplateAndDirectJdbcWrites() throws SQLException {
        try (var context = new SpringApplicationBuilder(DiscordApplication.class, RollbackTestConfiguration.class).run(
            "--spring.profiles.active=postgres",
            "--server.port=0",
            "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
            "--spring.datasource.username=" + POSTGRES.getUsername(),
            "--spring.datasource.password=" + POSTGRES.getPassword(),
            "--spring.flyway.locations=classpath:db/migration")) {
            assertThat(context.getEnvironment().getActiveProfiles()).containsExactly("postgres");
            var outcomes = ConditionEvaluationReport.get(context.getBeanFactory()).getConditionAndOutcomesBySource();
            assertThat(outcomes).hasEntrySatisfying(
                TransactionAutoConfiguration.class.getName() + "$EnableTransactionManagementConfiguration",
                conditions -> assertThat(conditions.isFullMatch()).isTrue());
            assertThat(context.getBean(AuthorizationProjectionStore.class))
                .asInstanceOf(type(Advised.class))
                .satisfies(projection -> assertThat(projection.getAdvisors())
                    .anySatisfy(advisor -> assertThat(advisor.getAdvice()).isInstanceOf(TransactionInterceptor.class)));
            var jdbc = context.getBean(JdbcTemplate.class);
            assertThat(context.getBean(DataSourceTransactionManager.class).getDataSource())
                .isSameAs(jdbc.getDataSource());
            jdbc.execute("create table transaction_probe (id integer primary key)");

            assertThatThrownBy(() -> context.getBean(TransactionalWrites.class).writeAndFail())
                .isExactlyInstanceOf(SQLException.class)
                .hasMessage("failure after both writes");
            try (var observer = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var statement = observer.createStatement();
                 var rows = statement.executeQuery("select id from transaction_probe")) {
                assertThat(rows.next()).isFalse();
            }
        }
    }

    private static AnnotationConfigApplicationContext postgresContext() {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().setActiveProfiles("postgres");
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
            "spring.datasource.url", POSTGRES.getJdbcUrl(),
            "spring.datasource.username", POSTGRES.getUsername(),
            "spring.datasource.password", POSTGRES.getPassword(),
            "spring.datasource.hikari.maximum-pool-size", "1")));
        context.register(PostgresPersistenceConfiguration.class);
        return context;
    }

    @TestConfiguration(proxyBeanMethods = false)
    @Import(TransactionalWrites.class)
    static class RollbackTestConfiguration {}

    static class TransactionalWrites {
        private final JdbcTemplate jdbc;
        private final DataSource dataSource;

        TransactionalWrites(JdbcTemplate jdbc, HikariDataSource pool) {
            this.jdbc = jdbc;
            this.dataSource = new TransactionAwareDataSourceProxy(pool);
        }

        @Transactional(rollbackFor = SQLException.class)
        public void writeAndFail() throws SQLException {
            jdbc.update("insert into transaction_probe values (1)");
            try (var connection = dataSource.getConnection();
                 var statement = connection.prepareStatement("insert into transaction_probe values (2)")) {
                assertThat(statement.executeUpdate()).isEqualTo(1);
            }
            assertThat(jdbc.queryForList("select id from transaction_probe order by id", Integer.class))
                .containsExactly(1, 2);
            throw new SQLException("failure after both writes");
        }
    }
}
