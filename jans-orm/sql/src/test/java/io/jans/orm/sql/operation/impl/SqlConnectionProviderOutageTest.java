/*
 * Janssen Project software is available under the Apache License (2004). See http://www.apache.org/licenses/ for full text.
 *
 * Copyright (c) 2026, Janssen Project
 */

package io.jans.orm.sql.operation.impl;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.testng.SkipException;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import io.jans.orm.exception.operation.ConnectionException;

/**
 * Checks, against a real PostgreSQL or MySQL server, that a pool pauses new physical connection
 * attempts while the database refuses connections and reconnects once it accepts them again.
 *
 * <p>The outage is simulated by a TCP proxy inside the test, between the pool and the server; the
 * server itself is never stopped or changed. The test only reads database metadata, so an empty
 * database is enough: the database named in the URL must exist (it may be empty).</p>
 *
 * <p>The test is skipped unless <code>JANS_TEST_SQL_URL</code> is set (it is not set in the Janssen
 * CI build). Variables: <code>JANS_TEST_SQL_URL</code> (for example
 * <code>jdbc:postgresql://postgres:5432/mydb</code> or <code>jdbc:mysql://mysql:3306/mydb</code>),
 * <code>JANS_TEST_SQL_USER</code>, <code>JANS_TEST_SQL_PASSWORD</code> and
 * <code>JANS_TEST_SQL_SCHEMA</code> (<code>public</code> for PostgreSQL, the database name for MySQL).</p>
 */
public class SqlConnectionProviderOutageTest {

    private static final String URL_VARIABLE = "JANS_TEST_SQL_URL";
    private static final String CONNECTION_EXCEPTION_SQL_STATE = "08001";
    // 1000 ms first pause minus at most 10% jitter
    private static final long MIN_PAUSE_MILLIS = 900;
    private static final int POSTGRESQL_DEFAULT_PORT = 5432;
    private static final int MYSQL_DEFAULT_PORT = 3306;
    // The first pause is at most 1000 ms, so recovery is expected well within this deadline; the clock is the real one
    private static final long RECOVERY_DEADLINE_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long POLL_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    private DatabaseProxy proxy;
    private SqlConnectionProvider provider;
    private Connection heldConnection;

    @BeforeMethod
    public void setUp() throws Exception {
        String url = System.getenv(URL_VARIABLE);
        if (url == null || url.isEmpty()) {
            throw new SkipException("Set " + URL_VARIABLE + " (and JANS_TEST_SQL_USER, JANS_TEST_SQL_PASSWORD,"
                    + " JANS_TEST_SQL_SCHEMA) to run the connection outage test");
        }
        URI serverUri = URI.create(url.substring("jdbc:".length()));
        int serverPort = serverUri.getPort();
        if (serverPort == -1) {
            serverPort = url.startsWith("jdbc:postgresql:") ? POSTGRESQL_DEFAULT_PORT : MYSQL_DEFAULT_PORT;
        }
        proxy = new DatabaseProxy(serverUri.getHost(), serverPort);

        Properties properties = new Properties();
        properties.setProperty("connection.uri", url.replace(serverUri.getAuthority(), "127.0.0.1:" + proxy.getPort()));
        properties.setProperty("auth.userName", valueOf("JANS_TEST_SQL_USER"));
        properties.setProperty("auth.userPassword", valueOf("JANS_TEST_SQL_PASSWORD"));
        properties.setProperty("db.schema.name", valueOf("JANS_TEST_SQL_SCHEMA"));
        properties.setProperty("connection.pool.max-total", "4");
        properties.setProperty("connection.pool.min-idle", "0");
        properties.setProperty("connection.pool.max-wait-time-millis", "2000");
        properties.setProperty("connection.pool.create-max-wait-time-millis", "5000");
        properties.setProperty("connection.pool.validation-enabled", "true");
        // Bound network operations of the driver: the breaker does not replace JDBC timeouts.
        boolean postgres = url.startsWith("jdbc:postgresql:");
        properties.setProperty("connection.driver-property.connectTimeout", postgres ? "5" : "5000");
        properties.setProperty("connection.driver-property.socketTimeout", postgres ? "10" : "10000");

        provider = new SqlConnectionProvider(properties);
        provider.create();
        assertTrue(provider.isCreated(), "The provider could not connect through the proxy");
        // The pool holds one idle connection after the start; keep it so that the next borrow needs a new one
        heldConnection = provider.getConnection();
    }

    @AfterMethod(alwaysRun = true)
    public void tearDown() throws Exception {
        try {
            if (heldConnection != null) {
                heldConnection.close();
            }
        } finally {
            heldConnection = null;
            if (provider != null) {
                provider.destroy();
                provider = null;
            }
            if (proxy != null) {
                proxy.close();
                proxy = null;
            }
        }
    }

    @Test(timeOut = 60000)
    public void refusedConnectionsArePausedAndExistingConnectionsStayUsable() throws Exception {
        int acceptedBeforeOutage = proxy.acceptedCount();
        proxy.refuse();

        long start = System.nanoTime();
        expectThrows(ConnectionException.class, provider::getConnection);
        for (int attempt = 0; attempt < 100; attempt++) {
            ConnectionException failure = expectThrows(ConnectionException.class, provider::getConnection);
            assertTrue(hasSqlState(failure, CONNECTION_EXCEPTION_SQL_STATE),
                    "Rejected attempt without SQLState 08001: " + failure);
        }

        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        int accepted = proxy.acceptedCount() - acceptedBeforeOutage;
        // Every pause is at least MIN_PAUSE_MILLIS (the first pause, 1000 ms, minus its 10% jitter; later
        // pauses are longer), so this bounds the probes on a machine of any speed
        long allowed = 1 + elapsedMillis / MIN_PAUSE_MILLIS;
        assertTrue(accepted >= 1 && accepted <= allowed, "Connections accepted: " + accepted + ", allowed 1 to "
                + allowed + " after " + elapsedMillis + " ms; proxy failure: " + proxy.failureDescription());
        assertEquals(selectOne(heldConnection), 1, "A connection opened before the outage must stay usable");
    }

    @Test(timeOut = 60000)
    public void oneProbeReconnectsAfterThePause() throws Exception {
        proxy.refuse();
        expectThrows(ConnectionException.class, provider::getConnection);
        int acceptedAtOutage = proxy.acceptedCount();
        proxy.forward();

        try (Connection recovered = awaitConnection()) {
            assertEquals(selectOne(recovered), 1);
        }

        assertEquals(proxy.acceptedCount() - acceptedAtOutage, 1,
                "Recovery must open exactly one new connection; proxy failure: " + proxy.failureDescription());
    }

    /** Polls until the pause is over and a probe succeeds; rejected attempts do not reach the database. */
    private Connection awaitConnection() {
        long deadline = System.nanoTime() + RECOVERY_DEADLINE_NANOS;
        while (true) {
            try {
                return provider.getConnection();
            } catch (ConnectionException failure) {
                if (System.nanoTime() - deadline >= 0) {
                    throw new AssertionError("The pool did not reconnect within the deadline", failure);
                }
                LockSupport.parkNanos(POLL_INTERVAL_NANOS);
            }
        }
    }

    private static String valueOf(String variable) {
        String value = System.getenv(variable);
        return value == null ? "" : value;
    }

    private static int selectOne(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("SELECT 1")) {
            assertTrue(result.next());
            return result.getInt(1);
        }
    }

    private static boolean hasSqlState(Throwable failure, String sqlState) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException && sqlState.equals(((SQLException) cause).getSQLState())) {
                return true;
            }
        }
        return false;
    }

    /**
     * A TCP proxy in front of the database. In refuse mode a new client is accepted and reset at once,
     * as a server that is down or restarting does; connections accepted earlier keep working.
     */
    private static final class DatabaseProxy implements AutoCloseable {
        private final ServerSocket serverSocket;
        private final String targetHost;
        private final int targetPort;
        private final AtomicInteger accepted = new AtomicInteger();
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();
        private volatile boolean refusing;
        private volatile boolean closed;
        private final AtomicReference<IOException> firstFailure = new AtomicReference<>();

        DatabaseProxy(String targetHost, int targetPort) throws IOException {
            this.targetHost = targetHost;
            this.targetPort = targetPort;
            this.serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread acceptor = new Thread(this::acceptLoop, "outage-test-proxy-acceptor");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        int getPort() {
            return serverSocket.getLocalPort();
        }

        int acceptedCount() {
            return accepted.get();
        }

        /** The first I/O error of the accept loop while the proxy was open, for assertion messages. */
        String failureDescription() {
            IOException failure = firstFailure.get();
            return failure == null ? "none" : failure.getClass().getName() + ": " + failure.getMessage();
        }

        void refuse() {
            refusing = true;
        }

        void forward() {
            refusing = false;
        }

        @Override
        public void close() {
            closed = true;
            closeQuietly(serverSocket);
            for (Socket socket : sockets) {
                closeQuietly(socket);
            }
        }

        private void acceptLoop() {
            while (!closed) {
                try {
                    Socket client = serverSocket.accept();
                    accepted.incrementAndGet();
                    sockets.add(client);
                    if (refusing) {
                        client.setSoLinger(true, 0);
                        client.close();
                    } else {
                        Socket server;
                        try {
                            server = new Socket(targetHost, targetPort);
                        } catch (IOException ex) {
                            closeQuietly(client);
                            throw ex;
                        }
                        sockets.add(server);
                        pump(client, server);
                        pump(server, client);
                    }
                } catch (IOException ex) {
                    if (closed) {
                        return;
                    }
                    firstFailure.compareAndSet(null, ex);
                }
            }
        }

        private void pump(Socket source, Socket destination) throws IOException {
            InputStream input = source.getInputStream();
            OutputStream output = destination.getOutputStream();
            Thread thread = new Thread(() -> {
                byte[] buffer = new byte[8192];
                try {
                    int read;
                    while ((read = input.read(buffer)) != -1) {
                        output.write(buffer, 0, read);
                        output.flush();
                    }
                } catch (IOException ex) {
                    // one side closed: end of this direction
                } finally {
                    closeQuietly(source);
                    closeQuietly(destination);
                }
            }, "outage-test-proxy-pump");
            thread.setDaemon(true);
            thread.start();
        }

        private static void closeQuietly(AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception ex) {
                // best effort while shutting the proxy down
            }
        }
    }
}
