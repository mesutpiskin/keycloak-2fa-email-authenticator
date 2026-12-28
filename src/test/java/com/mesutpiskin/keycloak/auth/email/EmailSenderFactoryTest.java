package com.mesutpiskin.keycloak.auth.email;

import com.mesutpiskin.keycloak.auth.email.model.EmailProviderType;
import com.mesutpiskin.keycloak.auth.email.service.EmailSender;
import com.mesutpiskin.keycloak.auth.email.service.EmailSenderFactory;
import com.mesutpiskin.keycloak.auth.email.service.impl.MailgunEmailSender;
import com.mesutpiskin.keycloak.auth.email.service.impl.SenderyEmailSender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.keycloak.models.KeycloakContext;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;

import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("EmailSenderFactory Tests")
class EmailSenderFactoryTest {

    private KeycloakSession session;
    private RealmModel realm;
    private UserModel user;

    @BeforeEach
    void setUp() {
        session = mock(KeycloakSession.class);
        realm = mock(RealmModel.class);
        user = mock(UserModel.class);
    }

    @Test
    void createsSenderySenderWithoutResolvingLocaleByDefault() {
        when(realm.isInternationalizationEnabled()).thenReturn(true);
        EmailSender sender = EmailSenderFactory.createEmailSender(EmailProviderType.fromString("sendery"),
                Map.of(EmailConstants.SENDERY_API_KEY, "test-key", EmailConstants.SENDERY_TEMPLATE_KEY, "login-code"),
                session, realm, user);

        assertInstanceOf(SenderyEmailSender.class, sender);
        assertEquals("Sendery", sender.getProviderName());
        assertTrue(sender.isAvailable());
        verifyNoInteractions(session);
    }

    @Test
    void usesTemplateLanguageWhenRealmInternationalizationIsDisabled() {
        when(realm.isInternationalizationEnabled()).thenReturn(false);

        EmailSenderFactory.createEmailSender(EmailProviderType.SENDERY,
                Map.of(EmailConstants.SENDERY_API_KEY, "test-key", EmailConstants.SENDERY_TEMPLATE_KEY, "login-code",
                        EmailConstants.SENDERY_USE_USER_LOCALE, "true"), session, realm, user);

        verifyNoInteractions(session);
    }

    @Test
    void resolvesKeycloakLocaleWhenBothSettingsAreEnabled() {
        when(realm.isInternationalizationEnabled()).thenReturn(true);
        KeycloakContext context = mock(KeycloakContext.class);
        when(session.getContext()).thenReturn(context);
        when(context.resolveLocale(user)).thenReturn(Locale.CANADA_FRENCH);

        EmailSenderFactory.createEmailSender(EmailProviderType.SENDERY,
                Map.of(EmailConstants.SENDERY_API_KEY, "test-key", EmailConstants.SENDERY_TEMPLATE_KEY, "login-code",
                        EmailConstants.SENDERY_USE_USER_LOCALE, "true"), session, realm, user);

        verify(context).resolveLocale(user);
    }

    @Test
    void requiresBothSenderySettings() {
        assertThrows(IllegalArgumentException.class, () -> EmailSenderFactory.createEmailSender(
                EmailProviderType.SENDERY, Map.of(EmailConstants.SENDERY_TEMPLATE_KEY, "login-code"), session, realm, user));
        assertThrows(IllegalArgumentException.class, () -> EmailSenderFactory.createEmailSender(
                EmailProviderType.SENDERY, Map.of(EmailConstants.SENDERY_API_KEY, "test-key"), session, realm, user));
    }

    @Test
    @DisplayName("Creates MailgunEmailSender when provider type is MAILGUN")
    void createsMailgunSender_whenProviderIsMailgun() {
        Map<String, String> config = Map.of(
                EmailConstants.MAILGUN_API_KEY, "key-test",
                EmailConstants.MAILGUN_DOMAIN, "mg.example.com",
                EmailConstants.MAILGUN_FROM_EMAIL, "noreply@example.com");

        EmailSender sender = EmailSenderFactory.createEmailSender(
                EmailProviderType.MAILGUN, config, session, realm, user);

        assertInstanceOf(MailgunEmailSender.class, sender);
        assertEquals("Mailgun", sender.getProviderName());
    }

    @Test
    @DisplayName("Throws IllegalArgumentException when Mailgun API key is missing")
    void throwsWhenMailgunApiKeyMissing() {
        Map<String, String> config = Map.of(
                EmailConstants.MAILGUN_DOMAIN, "mg.example.com",
                EmailConstants.MAILGUN_FROM_EMAIL, "noreply@example.com");

        assertThrows(IllegalArgumentException.class,
                () -> EmailSenderFactory.createEmailSender(
                        EmailProviderType.MAILGUN, config, session, realm, user));
    }

    @Test
    @DisplayName("Throws IllegalArgumentException when Mailgun domain is missing")
    void throwsWhenMailgunDomainMissing() {
        Map<String, String> config = Map.of(
                EmailConstants.MAILGUN_API_KEY, "key-test",
                EmailConstants.MAILGUN_FROM_EMAIL, "noreply@example.com");

        assertThrows(IllegalArgumentException.class,
                () -> EmailSenderFactory.createEmailSender(
                        EmailProviderType.MAILGUN, config, session, realm, user));
    }

    @Test
    @DisplayName("Throws IllegalArgumentException when Mailgun from email is missing")
    void throwsWhenMailgunFromEmailMissing() {
        Map<String, String> config = Map.of(
                EmailConstants.MAILGUN_API_KEY, "key-test",
                EmailConstants.MAILGUN_DOMAIN, "mg.example.com");

        assertThrows(IllegalArgumentException.class,
                () -> EmailSenderFactory.createEmailSender(
                        EmailProviderType.MAILGUN, config, session, realm, user));
    }

    @Test
    @DisplayName("Mailgun sender is available with valid configuration")
    void mailgunSenderIsAvailable_withValidConfig() {
        Map<String, String> config = Map.of(
                EmailConstants.MAILGUN_API_KEY, "key-test",
                EmailConstants.MAILGUN_DOMAIN, "mg.example.com",
                EmailConstants.MAILGUN_FROM_EMAIL, "noreply@example.com",
                EmailConstants.MAILGUN_REGION, "EU");

        EmailSender sender = EmailSenderFactory.createEmailSender(
                EmailProviderType.MAILGUN, config, session, realm, user);

        assertTrue(sender.isAvailable());
    }
}
