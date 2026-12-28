package com.mesutpiskin.keycloak.auth.email.service.impl;

import com.mesutpiskin.keycloak.auth.email.model.EmailMessage;
import com.mesutpiskin.keycloak.auth.email.model.EmailProviderType;
import com.mesutpiskin.keycloak.auth.email.service.EmailSender;
import org.jboss.logging.Logger;
import org.keycloak.email.EmailException;
import org.keycloak.util.JsonSerialization;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Sends the Keycloak OTP through a published Sendery template. */
public final class SenderyEmailSender implements EmailSender {

    private static final Logger logger = Logger.getLogger(SenderyEmailSender.class);
    private static final URI ENDPOINT = URI.create("https://sendery.co/api/v1/emails");
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private final String apiKey;
    private final String templateKey;
    private final Locale locale;
    private final HttpClient httpClient;

    public SenderyEmailSender(String apiKey, String templateKey, Locale locale) {
        this(apiKey, templateKey, locale, CLIENT);
    }

    SenderyEmailSender(String apiKey, String templateKey, Locale locale, HttpClient httpClient) {
        // Reject whitespace and non-printable header values without echoing the key in an exception.
        if (apiKey == null || !apiKey.matches("[!-~]+")) {
            throw new IllegalArgumentException("A valid Sendery API key is required");
        }
        if (templateKey == null || !templateKey.matches("[a-z0-9][a-z0-9_-]{0,99}")) {
            throw new IllegalArgumentException("A valid Sendery template key is required");
        }
        this.apiKey = apiKey;
        this.templateKey = templateKey;
        this.locale = locale;
        this.httpClient = httpClient;
    }

    @Override
    public void sendEmail(EmailMessage message) throws EmailException {
        Map<String, Object> variables = message.getTemplateData();
        if (!(variables.get("code") instanceof String code) || code.isBlank()) {
            throw new EmailException("Missing verification code for the Sendery template");
        }

        // Only share the three OTP variables, even if Keycloak adds more template data.
        Map<String, Object> data = new HashMap<>();
        data.put("username", variables.get("username"));
        data.put("code", code);
        data.put("ttl", variables.get("ttl"));
        Map<String, Object> payload = new HashMap<>();
        payload.put("to", message.getTo());
        payload.put("template", templateKey);
        payload.put("data", data);
        if (locale != null && !locale.getLanguage().isEmpty()) {
            payload.put("locale", locale.toLanguageTag());
        }

        try {
            HttpRequest request = HttpRequest.newBuilder(ENDPOINT)
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JsonSerialization.writeValueAsString(payload)))
                    .build();

            // Discard error bodies because they can contain submitted data.
            HttpResponse<byte[]> response = httpClient.send(request, info -> isAccepted(info.statusCode())
                    ? HttpResponse.BodySubscribers.ofByteArray()
                    : HttpResponse.BodySubscribers.replacing(null));
            if (!isAccepted(response.statusCode())) {
                throw new EmailException("Sendery API returned HTTP " + response.statusCode());
            }
            warnIfSandbox(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EmailException("Sendery request interrupted");
        } catch (IOException e) {
            throw new EmailException("Sendery request failed (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static boolean isAccepted(int status) {
        return status == 202 || status == 200;
    }

    private static void warnIfSandbox(byte[] body) {
        // Once accepted, never retry via SMTP. That could deliver a test code or duplicate a live email.
        try {
            if (JsonSerialization.mapper.readTree(body).hasNonNull("sandbox_url")) {
                logger.warn("Sendery accepted the email in Sandbox. No email was sent. Check the project and API key.");
            }
        } catch (IOException e) {
            logger.warn("Sendery accepted the email but the delivery mode could not be determined.");
        }
    }

    @Override
    public String getProviderName() {
        return EmailProviderType.SENDERY.getDisplayName();
    }

    @Override
    public boolean isAvailable() {
        // Both required settings are validated at construction and cannot change.
        return true;
    }
}
