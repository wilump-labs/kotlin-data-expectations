package io.github.kdataexpectations.jdbc

import io.github.kdataexpectations.core.ValidationException
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import kotlin.test.*

class ConnectionDisposalTest {
    private class PooledConnection(private val failAbort: Boolean, private val verifyClosed: Boolean = true) {
        var closed = false
        var returnedToPool = false
        val proxy = Proxy.newProxyInstance(Connection::class.java.classLoader,
            arrayOf(Connection::class.java)) { _, method, _ ->
            when (method.name) {
                "isClosed" -> closed
                "abort" -> {
                    if (failAbort) throw SQLException("Cannot abort pooled physical connection")
                    if (verifyClosed) closed = true
                    null
                }
                "close" -> {
                    returnedToPool = true
                    null
                }
                else -> throw UnsupportedOperationException(method.name)
            }
        } as Connection
    }

    @Test
    fun `failed abort does not recycle damaged pooled connection`() {
        val pool = PooledConnection(failAbort = true)
        val error = assertFailsWith<ValidationException> { discard(pool.proxy, null) }
        assertEquals("RESOURCE_ERROR", error.code)
        assertFalse(pool.returnedToPool)
    }

    @Test
    fun `failed pool eviction does not fall back to ordinary close`() {
        val pool = PooledConnection(failAbort = false)
        val error = assertFailsWith<ValidationException> {
            discard(pool.proxy) { throw SQLException("Eviction failed") }
        }
        assertEquals("RESOURCE_ERROR", error.code)
        assertFalse(pool.returnedToPool)
    }

    @Test
    fun `unconfirmed abort leaves connection checked out`() {
        val pool = PooledConnection(failAbort = false, verifyClosed = false)
        assertFailsWith<ValidationException> { discard(pool.proxy, null) }
        assertFalse(pool.returnedToPool)
    }

    @Test
    fun `confirmed physical abort can release proxy`() {
        val pool = PooledConnection(failAbort = false)
        discard(pool.proxy, null)
        assertTrue(pool.closed)
        assertTrue(pool.returnedToPool)
    }
}
