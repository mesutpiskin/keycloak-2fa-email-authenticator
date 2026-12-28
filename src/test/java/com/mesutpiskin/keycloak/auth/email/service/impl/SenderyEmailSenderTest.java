package com.mesutpiskin.keycloak.auth.email.service.impl;

import com.mesutpiskin.keycloak.auth.email.model.EmailMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.keycloak.email.EmailException;
import org.keycloak.util.JsonSerialization;
import org.mockito.ArgumentCaptor;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class SenderyEmailSenderTest {

    private static final String USERNAME = "Renée \"テスト\"";
    private final HttpClient client = mock(HttpClient.class);
    private final SenderyEmailSender sender = new SenderyEmailSender("test-key", "login-code", null, client);
    private final EmailMessage message = EmailMessage.builder()
            .to("user@example.com")
            .subject("Keycloak subject")
            .htmlBody("<p>Keycloak body</p>")
            .templateData(Map.of("username", USERNAME, "code", "001234", "ttl", 300, "extra", "private"))
            .build();

    private void respondWith(int status) throws Exception {
        respondWith(status, "{\"status\":\"queued\"}");
    }

    private void respondWith(int status, String body) throws Exception {
        HttpResponse<?> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        doReturn(body.getBytes(StandardCharsets.UTF_8)).when(response).body();
        doReturn(response).when(client).send(any(), any());
    }

    private Handler sendAndCaptureLogs() throws EmailException {
        Logger logger = Logger.getLogger(SenderyEmailSender.class.getName());
        Handler handler = mock(Handler.class);
        logger.addHandler(handler);
        try {
            sender.sendEmail(message);
        } finally {
            logger.removeHandler(handler);
        }
        return handler;
    }

    private HttpRequest sentRequest() throws Exception {
        ArgumentCaptor<HttpRequest> request = ArgumentCaptor.forClass(HttpRequest.class);
        verify(client).send(request.capture(), any());
        return request.getValue();
    }

    private Map<?, ?> payload(HttpRequest request) throws Exception {
        var subscriber = HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8);
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            public void onSubscribe(Flow.Subscription subscription) { subscriber.onSubscribe(subscription); }
            public void onNext(ByteBuffer bytes) { subscriber.onNext(List.of(bytes)); }
            public void onError(Throwable error) { subscriber.onError(error); }
            public void onComplete() { subscriber.onComplete(); }
        });
        return JsonSerialization.readValue(subscriber.getBody().toCompletableFuture().get(2, TimeUnit.SECONDS), Map.class);
    }

    @Test
    void sendsOnlyOtpDataAndUsesTheTemplateLanguageByDefault() throws Exception {
        respondWith(202);
        verifyNoInteractions(sendAndCaptureLogs());

        HttpRequest request = sentRequest();
        assertEquals("POST", request.method());
        assertEquals("https://sendery.co/api/v1/emails", request.uri().toString());
        assertEquals("Bearer test-key", request.headers().firstValue("Authorization").orElseThrow());
        assertEquals("application/json", request.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("application/json", request.headers().firstValue("Accept").orElseThrow());
        assertTrue(request.timeout().isPresent());
        assertEquals(Map.of("to", "user@example.com", "template", "login-code",
                "data", Map.of("username", USERNAME, "code", "001234", "ttl", 300)), payload(request));
    }

    @Test
    void sendsTheFullLanguageTagWhenRequested() throws Exception {
        respondWith(200);
        new SenderyEmailSender("test-key", "login-code", Locale.CANADA_FRENCH, client).sendEmail(message);
        assertEquals("fr-CA", payload(sentRequest()).get("locale"));
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 202})
    void warnsAboutSandboxWithoutExposingResponseDetailsOrTriggeringFallback(int status) throws Exception {
        respondWith(status, """
                {"status":"queued","sandbox_url":"https://example.com/private","extra":"sensitive"}
                """);

        Handler logs = sendAndCaptureLogs();
        ArgumentCaptor<LogRecord> warning = ArgumentCaptor.forClass(LogRecord.class);
        verify(logs).publish(warning.capture());
        LogRecord record = warning.getValue();
        assertEquals(Level.WARNING.intValue(), record.getLevel().intValue());
        assertTrue(record.getMessage().contains("Sandbox"));
        assertFalse(record.getMessage().contains("example.com"));
        assertFalse(record.getMessage().contains("sensitive"));
        assertNull(record.getThrown());
    }

    @Test
    void malformedSuccessBodyDoesNotTriggerFallbackOrLeakDetails() throws Exception {
        respondWith(202, "sensitive response");
        Handler logs = sendAndCaptureLogs();
        ArgumentCaptor<LogRecord> warning = ArgumentCaptor.forClass(LogRecord.class);
        verify(logs).publish(warning.capture());
        assertFalse(warning.getValue().getMessage().contains("sensitive"));
        assertNull(warning.getValue().getThrown());
    }

    @Test
    void rejectsInvalidSettingsWithoutExposingTheKey() {
        var error = assertThrows(IllegalArgumentException.class,
                () -> new SenderyEmailSender("test-key\n", "login-code", null, client));
        assertFalse(error.getMessage().contains("test-key"));
        assertThrows(IllegalArgumentException.class,
                () -> new SenderyEmailSender("test-key", "Login code", null, client));
    }

    @Test
    void doesNotSendAnEmptyCode() {
        EmailMessage empty = EmailMessage.builder().to("user@example.com").subject("Login").build();
        assertThrows(EmailException.class, () -> sender.sendEmail(empty));
        verifyNoInteractions(client);
    }

    @ParameterizedTest
    @ValueSource(ints = {302, 401, 402, 403, 409, 422, 429, 500})
    void reportsOnlyTheStatusToKeycloak(int status) throws Exception {
        respondWith(status, "{\"error\":\"sensitive request data\"}");
        var error = assertThrows(EmailException.class, () -> sender.sendEmail(message));
        assertEquals("Sendery API returned HTTP " + status, error.getMessage());
        verify(client).send(any(), any());
    }

    @Test
    void timeoutIsAnEmailFailureWithoutRequestDetails() throws Exception {
        when(client.send(any(), any())).thenThrow(new HttpTimeoutException("sensitive request details"));
        var error = assertThrows(EmailException.class, () -> sender.sendEmail(message));
        assertEquals("Sendery request failed (HttpTimeoutException)", error.getMessage());
        assertNull(error.getCause());
    }

    @Test
    void preservesInterruptStatus() throws Exception {
        when(client.send(any(), any())).thenThrow(new InterruptedException());
        try {
            assertThrows(EmailException.class, () -> sender.sendEmail(message));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }
}
