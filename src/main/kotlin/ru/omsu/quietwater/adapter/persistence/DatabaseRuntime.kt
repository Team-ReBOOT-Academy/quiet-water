package ru.omsu.quietwater.adapter.persistence

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import org.slf4j.LoggerFactory
import ru.omsu.quietwater.adapter.config.EnvConfig
import ru.omsu.quietwater.application.port.outbound.ComponentStatus
import ru.omsu.quietwater.application.port.outbound.HealthProbe
import ru.omsu.quietwater.application.port.outbound.ProbeResult
import ru.omsu.quietwater.application.port.outbound.RunStateStore

class DatabaseRuntime(
    private val config: EnvConfig
) : AutoCloseable, HealthProbe {
    private val logger = LoggerFactory.getLogger(DatabaseRuntime::class.java)
    private val dataSource: HikariDataSource? = if (config.isDatabaseConfigured()) dataSource() else null
    val store: RunStateStore? = dataSource?.let { PostgresRunState(it) }

    override val componentName: String = COMPONENT_NAME

    fun migrate(): Boolean {
        val source = dataSource ?: return false
        return try {
            Flyway.configure().dataSource(source).load().migrate()
            true
        } catch (error: Exception) {
            logger.error("Миграция базы не выполнена: {}", error.javaClass.simpleName)
            false
        }
    }

    override fun inspect(): ProbeResult {
        if (!config.isDatabaseConfigured() || store == null) {
            return ProbeResult(
                status = ComponentStatus.DOWN,
                details = config.databaseUnconfiguredDetails,
                countsTowardOverall = false
            )
        }
        return try {
            if (store.ping()) {
                ProbeResult(ComponentStatus.UP, config.databaseUpDetails)
            } else {
                ProbeResult(ComponentStatus.DOWN, config.databaseUnavailableDetails)
            }
        } catch (error: Exception) {
            ProbeResult(ComponentStatus.DOWN, config.databaseUnavailableDetails)
        }
    }

    override fun close() {
        dataSource?.close()
    }

    private fun dataSource(): HikariDataSource {
        val pool = HikariConfig()
        pool.jdbcUrl = config.databaseJdbcUrl
        pool.username = config.databaseUser
        pool.password = config.databasePassword
        pool.maximumPoolSize = 3
        pool.initializationFailTimeout = -1
        return HikariDataSource(pool)
    }

    companion object {
        const val COMPONENT_NAME: String = "database"
    }
}
