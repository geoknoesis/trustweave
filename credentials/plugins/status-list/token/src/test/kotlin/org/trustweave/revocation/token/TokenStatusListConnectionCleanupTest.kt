package org.trustweave.revocation.token

import kotlinx.coroutines.runBlocking
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Test
import org.trustweave.credential.model.StatusPurpose
import org.trustweave.did.identifiers.VerificationMethodId
import org.trustweave.kms.Algorithm
import org.trustweave.kms.results.GenerateKeyResult
import org.trustweave.testkit.kms.InMemoryKeyManagementService
import java.io.PrintWriter
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TokenStatusListConnectionCleanupTest {
    private class TrackingDataSource(
        private val delegate: DataSource,
    ) : DataSource {
        val openStatements = AtomicInteger(0)
        val openResultSets = AtomicInteger(0)
        val autoCommitFalseCount = AtomicInteger(0)
        val autoCommitTrueCount = AtomicInteger(0)
        val connectionsReturnedWithAutoCommitFalse = AtomicInteger(0)

        override fun getConnection(): Connection = wrapConnection(delegate.connection)

        override fun getConnection(
            username: String?,
            password: String?,
        ): Connection = wrapConnection(delegate.getConnection(username, password))

        private fun wrapConnection(conn: Connection): Connection {
            var currentAutoCommit = conn.autoCommit
            return Proxy.newProxyInstance(
                Connection::class.java.classLoader,
                arrayOf(Connection::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "setAutoCommit" -> {
                        val value = args[0] as Boolean
                        currentAutoCommit = value
                        if (value) autoCommitTrueCount.incrementAndGet() else autoCommitFalseCount.incrementAndGet()
                        method.invoke(conn, *args)
                    }
                    "close" -> {
                        if (!currentAutoCommit) connectionsReturnedWithAutoCommitFalse.incrementAndGet()
                        method.invoke(conn)
                    }
                    "prepareStatement" -> {
                        val stmt = method.invoke(conn, *(args ?: emptyArray())) as PreparedStatement
                        openStatements.incrementAndGet()
                        wrapStatement(stmt)
                    }
                    else -> method.invoke(conn, *(args ?: emptyArray()))
                }
            } as Connection
        }

        private fun wrapStatement(stmt: PreparedStatement): PreparedStatement {
            var closed = false
            return Proxy.newProxyInstance(
                PreparedStatement::class.java.classLoader,
                arrayOf(PreparedStatement::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "close" -> {
                        if (!closed) {
                            closed = true
                            openStatements.decrementAndGet()
                        }
                        method.invoke(stmt)
                    }
                    "executeQuery" -> {
                        val rs = method.invoke(stmt, *(args ?: emptyArray())) as ResultSet
                        openResultSets.incrementAndGet()
                        wrapResultSet(rs)
                    }
                    else -> method.invoke(stmt, *(args ?: emptyArray()))
                }
            } as PreparedStatement
        }

        private fun wrapResultSet(rs: ResultSet): ResultSet {
            var closed = false
            return Proxy.newProxyInstance(
                ResultSet::class.java.classLoader,
                arrayOf(ResultSet::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "close" -> {
                        if (!closed) {
                            closed = true
                            openResultSets.decrementAndGet()
                        }
                        method.invoke(rs)
                    }
                    else -> method.invoke(rs, *(args ?: emptyArray()))
                }
            } as ResultSet
        }

        override fun getLogWriter(): PrintWriter? = delegate.logWriter

        override fun setLogWriter(out: PrintWriter?) {
            delegate.logWriter = out
        }

        override fun setLoginTimeout(seconds: Int) {
            delegate.loginTimeout = seconds
        }

        override fun getLoginTimeout(): Int = delegate.loginTimeout

        override fun getParentLogger(): Logger = delegate.parentLogger

        override fun <T : Any?> unwrap(iface: Class<T>?): T = delegate.unwrap(iface)

        override fun isWrapperFor(iface: Class<*>?): Boolean = delegate.isWrapperFor(iface)
    }

    @Test
    fun `all PreparedStatements and ResultSets are closed and autoCommit is restored on success and error`() =
        runBlocking<Unit> {
            val h2 =
                JdbcDataSource().apply {
                    setURL("jdbc:h2:mem:tsl_cleanup_${UUID.randomUUID()};DB_CLOSE_DELAY=-1")
                    user = "sa"
                    password = ""
                }
            val tracking = TrackingDataSource(h2)
            val kms = InMemoryKeyManagementService()
            val key = (kms.generateKey(Algorithm.Ed25519) as GenerateKeyResult.Success).keyHandle
            val issuerDid = "did:key:zIssuerCleanup"
            val manager =
                TokenStatusListManager(
                    dataSource = tracking,
                    kms = kms,
                    issuerDid = issuerDid,
                    statusListUri = "https://issuer.example/status/1",
                    issuerKeyId = VerificationMethodId.parse("$issuerDid#${key.id.value}"),
                )

            val listId = manager.createStatusList(issuerDid, StatusPurpose.REVOCATION, 64)
            manager.assignCredentialIndex("cred-1", listId)
            manager.revokeCredential("cred-1", listId)
            manager.revokeCredentials(listOf("cred-2", "cred-3"), listId)
            manager.getCredentialIndex("cred-1", listId)
            manager.getStatusListStatistics(listId)
            manager.listStatusLists(issuerDid)
            manager.expandStatusList(listId, 32)
            manager.buildStatusListToken(listId, ttlSeconds = 60)

            // Trigger an error path inside a transaction (duplicate explicit index)
            assertFailsWith<IllegalArgumentException> {
                manager.assignCredentialIndex("cred-dup", listId, index = 0)
            }

            manager.deleteStatusList(listId)

            assertEquals(0, tracking.openStatements.get(), "Every PreparedStatement must be closed")
            assertEquals(0, tracking.openResultSets.get(), "Every ResultSet must be closed")
            assertEquals(
                0,
                tracking.connectionsReturnedWithAutoCommitFalse.get(),
                "Every connection returned to pool must have autoCommit restored to true",
            )
            assertTrue(tracking.autoCommitFalseCount.get() > 0)
            assertEquals(tracking.autoCommitFalseCount.get(), tracking.autoCommitTrueCount.get())
        }
}
