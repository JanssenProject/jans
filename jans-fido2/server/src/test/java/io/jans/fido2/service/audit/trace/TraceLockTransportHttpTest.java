/*
 * Janssen Project software is available under the MIT License (2008). See http://opensource.org/licenses/MIT for full text.
 *
 * Copyright (c) 2020, Janssen Project
 */

package io.jans.fido2.service.audit.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import jakarta.ws.rs.ProcessingException;

/**
 * The real HTTP behaviour of {@link TraceLockTransport#httpPost}, against a local HTTP server. The retry and
 * classification rules are tested with fakes in {@link TraceLockTransportTest}; these tests check what the
 * transport sends and what it reads back. The JDK's built-in server is used so the test adds no dependencies.
 */
class TraceLockTransportHttpTest {

	private static final String PATH = "/api/v1/audit/trace";
	private static final String RECORD = "{\"record_id\":\"rec-1\",\"event\":{}}";

	private HttpServer server;
	private ExecutorService executor;
	private final AtomicReference<String> receivedAuthorization = new AtomicReference<>();
	private final AtomicReference<String> receivedBody = new AtomicReference<>();

	@BeforeEach
	void startServer() throws IOException {
		server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		executor = Executors.newCachedThreadPool();
		server.setExecutor(executor);
		server.start();
	}

	@AfterEach
	void stopServer() {
		try {
			server.stop(0);
		} finally {
			// stop() leaves the executor running; this also interrupts a handler that is still delaying its reply
			executor.shutdownNow();
		}
	}

	private String endpoint() {
		return "http://localhost:" + server.getAddress().getPort() + PATH;
	}

	/** Replies to the next request with the given status, optional headers and body; records what was received. */
	private void respond(int status, String retryAfter, String body, long delayMillis) {
		server.createContext(PATH, (HttpExchange exchange) -> {
			receivedAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
			receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			if (delayMillis > 0) {
				sleep(delayMillis);
			}
			if (retryAfter != null) {
				exchange.getResponseHeaders().add("Retry-After", retryAfter);
			}
			byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
			if (body != null) {
				exchange.getResponseHeaders().add("Content-Type", "application/problem+json");
			}
			exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
			if (bytes.length > 0) {
				try (OutputStream out = exchange.getResponseBody()) {
					out.write(bytes);
				}
			}
			exchange.close();
		});
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	@Test
	void httpPost_sendsTheBearerTokenAndTheRecordUnchanged() {
		respond(202, null, null, 0);

		TraceLockTransport.PostResult result = new TraceLockTransport().httpPost(endpoint(), "tok-123", RECORD);

		assertEquals(202, result.status);
		assertEquals("Bearer tok-123", receivedAuthorization.get());
		assertEquals(RECORD, receivedBody.get());
	}

	@Test
	void httpPost_readsRetryAfterAndTheErrorBody() {
		respond(503, "7", "{\"retryable\":true}", 0);

		TraceLockTransport.PostResult result = new TraceLockTransport().httpPost(endpoint(), "tok", RECORD);

		assertEquals(503, result.status);
		assertEquals("7", result.retryAfter);
		assertEquals("{\"retryable\":true}", result.body);
	}

	@Test
	void httpPost_returnsTheStatusOf401() {
		respond(401, null, null, 0);

		TraceLockTransport.PostResult result = new TraceLockTransport().httpPost(endpoint(), "expired", RECORD);

		assertEquals(401, result.status);
		assertNull(result.retryAfter);
	}

	@Test
	void httpPost_returnsAProblemDetailsBodyOn400() {
		respond(400, null, "{\"code\":\"SIGNATURE_INVALID\",\"retryable\":false}", 0);

		TraceLockTransport.PostResult result = new TraceLockTransport().httpPost(endpoint(), "tok", RECORD);

		assertEquals(400, result.status);
		assertEquals("{\"code\":\"SIGNATURE_INVALID\",\"retryable\":false}", result.body);
	}

	/** A reply slower than the read timeout surfaces as an exception, which the transport treats as retryable. */
	@Test
	void httpPost_ifLockIsSlowerThanTheReadTimeout_throws() {
		respond(202, null, null, 12_000);

		assertThrows(ProcessingException.class,
				() -> new TraceLockTransport().httpPost(endpoint(), "tok", RECORD));
	}
}
