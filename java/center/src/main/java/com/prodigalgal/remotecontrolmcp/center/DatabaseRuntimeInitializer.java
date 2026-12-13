package com.prodigalgal.remotecontrolmcp.center;

import com.prodigalgal.remotecontrolmcp.protocol.RuntimeEnvironment;
import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.function.Supplier;
import javax.sql.DataSource;
import liquibase.integration.spring.SpringLiquibase;
import org.springframework.beans.factory.support.BeanDefinitionBuilder;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Registers the PostgreSQL adapter from the runtime environment.
 *
 * <p>This initializer runs after the environment has been prepared but before
 * the application context creates any services. Unlike a Spring conditional,
 * it is not evaluated during Native Image AOT analysis, so a single native
 * binary can still support both memory protocol smoke tests and production
 * PostgreSQL deployments.</p>
 */
public final class DatabaseRuntimeInitializer
        implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        var environment = context.getEnvironment();
        if (!"postgres".equalsIgnoreCase(setting(environment,
                "RCM_CENTER_PERSISTENCE_MODE", "rcm.persistence.mode", "memory"))) {
            return;
        }

        var registry = (BeanDefinitionRegistry) context.getBeanFactory();
        var beanFactory = context.getBeanFactory();
        var url = requiredSetting(environment, "RCM_CENTER_DATABASE_URL", "rcm.database.url");
        var username = requiredSetting(environment, "RCM_CENTER_DATABASE_USERNAME", null);
        var password = setting(environment, "RCM_CENTER_DATABASE_PASSWORD", null, "");
        var liquibaseEnabled = Boolean.parseBoolean(setting(environment,
                "RCM_CENTER_LIQUIBASE_ENABLED", null, "true"));
        var artifactBackend = setting(environment, "RCM_CENTER_ARTIFACT_STORE", "rcm.artifact.store", "filesystem").trim();
        var dedupEnabled = Boolean.parseBoolean(setting(environment, "RCM_CENTER_ARTIFACT_DEDUP_ENABLED", null, "false"));
        var compressionMode = setting(environment, "RCM_CENTER_ARTIFACT_COMPRESSION", null, "off");
        var spoolDir = setting(environment, "RCM_CENTER_TRANSFER_SPOOL_ROOT", null, defaultSpoolRoot()).trim();

        Supplier<ArtifactStore> artifactStoreSupplier;
        if ("filesystem".equalsIgnoreCase(artifactBackend)) {
            var artifactRoot = setting(environment, "RCM_CENTER_ARTIFACT_ROOT", null, defaultArtifactRoot()).trim();
            if (artifactRoot.isEmpty()) throw new IllegalStateException("RCM_CENTER_ARTIFACT_ROOT is required in postgres mode");
            var baseStore = wrapArtifactStore(new FileSystemArtifactStore(Path.of(artifactRoot)), dedupEnabled, compressionMode, spoolDir);
            artifactStoreSupplier = () -> baseStore;
        } else if ("http".equalsIgnoreCase(artifactBackend)) {
            var baseUrl = requiredSetting(environment, "RCM_CENTER_ARTIFACT_HTTP_BASE_URL", "rcm.artifact.http.base-url");
            var token = setting(environment, "RCM_CENTER_ARTIFACT_HTTP_TOKEN", "rcm.artifact.http.token", "");
            var timeout = parseDurationSeconds(setting(environment, "RCM_CENTER_ARTIFACT_HTTP_TIMEOUT_SECONDS",
                    "rcm.artifact.http.timeout-seconds", "30"));
            var baseStore = wrapArtifactStore(new HttpArtifactStore(URI.create(baseUrl), token, timeout), dedupEnabled, compressionMode, spoolDir);
            artifactStoreSupplier = () -> baseStore;
        } else if ("postgres".equalsIgnoreCase(artifactBackend)) {
            artifactStoreSupplier = () -> wrapArtifactStore(
                    new PostgresArtifactStore(beanFactory.getBean(JdbcTemplate.class),
                            beanFactory.getBean(TransactionTemplate.class)),
                    dedupEnabled, compressionMode, spoolDir);
        } else {
            throw new IllegalStateException("RCM_CENTER_ARTIFACT_STORE must be filesystem (default), postgres, or http");
        }

        register(registry, "dataSource", HikariDataSource.class,
                () -> DatabaseConfiguration.dataSource(url, username, password), "close");
        register(registry, "jdbcTemplate", JdbcTemplate.class,
                () -> DatabaseConfiguration.jdbcTemplate(beanFactory.getBean(DataSource.class)), null);
        register(registry, "transactionManager", JdbcTransactionManager.class,
                () -> DatabaseConfiguration.transactionManager(beanFactory.getBean(DataSource.class)), null);
        register(registry, "transactionTemplate", TransactionTemplate.class,
                () -> DatabaseConfiguration.transactionTemplate(beanFactory.getBean(JdbcTransactionManager.class)), null);
        register(registry, "liquibase", SpringLiquibase.class,
                () -> DatabaseConfiguration.liquibase(beanFactory.getBean(DataSource.class), liquibaseEnabled), null);
        register(registry, "artifactStore", ArtifactStore.class, artifactStoreSupplier, null);
    }

    private static ArtifactStore wrapArtifactStore(ArtifactStore store, boolean dedupEnabled,
                                                   String compressionMode, String spoolDir) {
        ArtifactStore wrapped = store;
        if (dedupEnabled) {
            wrapped = new ContentAddressedArtifactStore(wrapped);
        }
        if ("gzip".equalsIgnoreCase(compressionMode)) {
            wrapped = new GzipArtifactStore(wrapped, Path.of(spoolDir));
        }
        return wrapped;
    }

    private static <T> void register(BeanDefinitionRegistry registry, String name, Class<T> type,
                                     Supplier<T> supplier, String destroyMethod) {
        if (registry.containsBeanDefinition(name)) return;
        var definition = BeanDefinitionBuilder.rootBeanDefinition(type).getBeanDefinition();
        definition.setInstanceSupplier(supplier);
        if (destroyMethod != null) definition.setDestroyMethodName(destroyMethod);
        registry.registerBeanDefinition(name, definition);
    }

    private static String requiredSetting(Environment environment, String envKey, String propertyKey) {
        var value = setting(environment, envKey, propertyKey, "").trim();
        if (value.isEmpty()) throw new IllegalStateException(envKey + " is required in postgres mode");
        return value;
    }

    private static String setting(Environment environment, String envKey, String propertyKey, String defaultValue) {
        var value = environment.getProperty(envKey);
        if (value == null && propertyKey != null) value = environment.getProperty(propertyKey);
        if (value == null) value = System.getProperty(envKey);
        if (value == null) value = RuntimeEnvironment.get(envKey);
        return value == null ? defaultValue : value;
    }

    private static Duration parseDurationSeconds(String value) {
        try {
            var seconds = Long.parseLong(value == null || value.isBlank() ? "30" : value.trim());
            if (seconds < 1 || seconds > 120) throw new IllegalStateException("RCM_CENTER_ARTIFACT_HTTP_TIMEOUT_SECONDS must be between 1 and 120");
            return Duration.ofSeconds(seconds);
        } catch (NumberFormatException exception) {
            throw new IllegalStateException("RCM_CENTER_ARTIFACT_HTTP_TIMEOUT_SECONDS must be an integer", exception);
        }
    }

    private static String defaultArtifactRoot() {
        return System.getProperty("os.name", "").toLowerCase().contains("win")
                ? Path.of(RuntimeEnvironment.getOrDefault("ProgramData", "."), "remote-control-mcp-center", "artifacts").toString()
                : "/var/lib/remote-control-mcp-center/artifacts";
    }

    private static String defaultSpoolRoot() {
        return Path.of(System.getProperty("java.io.tmpdir", "."), "remote-control-mcp-transfer").toString();
    }
}
