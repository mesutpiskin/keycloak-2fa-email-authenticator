package com.mesutpiskin.keycloak.auth.email;

import com.mesutpiskin.keycloak.auth.email.model.EmailMessage;
import com.mesutpiskin.keycloak.auth.email.service.impl.SenderyEmailSender;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.keycloak.authentication.AuthenticationFlowContext;
import org.keycloak.authentication.RequiredActionContext;
import org.keycloak.authentication.authenticators.browser.AbstractUsernameFormAuthenticator;
import org.keycloak.email.EmailException;
import org.keycloak.email.EmailTemplateProvider;
import org.keycloak.events.EventType;
import org.keycloak.forms.login.LoginFormsProvider;
import org.keycloak.http.HttpRequest;
import org.keycloak.models.AuthenticationExecutionModel;
import org.keycloak.models.AuthenticationFlowModel;
import org.keycloak.models.AuthenticatorConfigModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.SubjectCredentialManager;
import org.keycloak.models.UserModel;
import org.keycloak.sessions.AuthenticationSessionModel;
import org.keycloak.sessions.RootAuthenticationSessionModel;
import org.mockito.Answers;

import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Tests the user events the login step and the enrolment leave behind. */
@DisplayName("Email OTP user events")
class EmailOtpEventTest {

    private final Map<String, String> notes = new HashMap<>();
    private final Map<String, String> config = new HashMap<>();
    private final MultivaluedHashMap<String, String> formData = new MultivaluedHashMap<>();
    private final HttpRequest httpRequest = mock(HttpRequest.class);
    private final KeycloakSession keycloakSession = mock(KeycloakSession.class);
    private final EmailTemplateProvider smtp = mock(EmailTemplateProvider.class);
    private final AuthenticationSessionModel authSession = mock(AuthenticationSessionModel.class);
    private final RealmModel realm = mock(RealmModel.class);
    private final UserModel user = mock(UserModel.class);
    private final LoginFormsProvider form = mock(LoginFormsProvider.class, Answers.RETURNS_SELF);
    private String emailedCode;

    @BeforeEach
    void setUp() throws EmailException {
        when(httpRequest.getDecodedFormParameters()).thenReturn(formData);
        when(keycloakSession.getProvider(EmailTemplateProvider.class)).thenReturn(smtp);
        doAnswer(inv -> emailedCode = (String) inv.<Map<String, Object>>getArgument(3).get("code"))
                .when(smtp).send(anyString(), anyList(), anyString(), anyMap());

        when(authSession.getAuthNote(anyString())).thenAnswer(inv -> notes.get(inv.<String>getArgument(0)));
        doAnswer(inv -> notes.put(inv.getArgument(0), inv.getArgument(1)))
                .when(authSession).setAuthNote(anyString(), anyString());
        doAnswer(inv -> notes.remove(inv.<String>getArgument(0))).when(authSession).removeAuthNote(anyString());
        RootAuthenticationSessionModel root = mock(RootAuthenticationSessionModel.class);
        when(root.getId()).thenReturn("root-session");
        when(authSession.getParentSession()).thenReturn(root);

        when(realm.getName()).thenReturn("test");
        when(user.getId()).thenReturn("user-id");
        when(user.getUsername()).thenReturn("alice");
        when(user.getEmail()).thenReturn("alice@example.com");
        doReturn(mock(Response.class)).when(form).createForm(anyString());
    }

    private void submit(String field, String value) {
        formData.clear();
        formData.putSingle(field, value);
    }

    private void endCooldown() {
        notes.replace(EmailConstants.CODE_RESEND_AVAILABLE_AFTER, "0");
        notes.replace(EmailAuthenticatorRequiredAction.SETUP_RESEND_AVAILABLE_AFTER, "0");
    }

    private static void assertAction(EmailOtpEvent action, EventType type, String error, RecordedEvents.Sent event) {
        assertEquals(action.name(), event.details().get(EmailOtpEvent.DETAIL));
        assertEquals(type, event.type());
        assertEquals(error, event.error());
        assertEquals("user-id", event.userId());
    }

    private void assertNoCodeIn(RecordedEvents events) {
        assertNotNull(emailedCode);
        events.sent.forEach(event -> assertFalse(event.details().toString().contains(emailedCode),
                "The code must never reach an event: " + event));
    }

    @Nested
    @DisplayName("Login")
    class Login {

        private final RecordedEvents events = new RecordedEvents(EventType.LOGIN);
        private final AuthenticationFlowContext context = mock(AuthenticationFlowContext.class);
        private final EmailAuthenticatorForm authenticator = new EmailAuthenticatorFormTest.BfpTestableForm();

        @BeforeEach
        void setUp() {
            when(context.getEvent()).thenReturn(events.current);
            when(context.getHttpRequest()).thenReturn(httpRequest);
            when(context.getSession()).thenReturn(keycloakSession);
            when(context.getAuthenticationSession()).thenReturn(authSession);
            when(context.getRealm()).thenReturn(realm);
            when(context.getUser()).thenReturn(user);
            when(context.form()).thenReturn(form);
            AuthenticationExecutionModel execution = new AuthenticationExecutionModel();
            execution.setId("execution");
            when(context.getExecution()).thenReturn(execution);
            AuthenticatorConfigModel model = new AuthenticatorConfigModel();
            model.setConfig(config);
            when(context.getAuthenticatorConfig()).thenReturn(model);
        }

        @Test
        @DisplayName("The first email is recorded with the user, address, provider and session, and leaves the login event alone")
        void sent() {
            authenticator.authenticate(context);

            assertEquals(1, events.sent.size());
            assertAction(EmailOtpEvent.EMAIL_OTP_SENT, EventType.SEND_VERIFY_EMAIL, null, events.sent.get(0));
            assertEquals(Map.of("username", "alice", "email", "alice@example.com", "code_id", "root-session",
                    "email_otp_event", "EMAIL_OTP_SENT", "email_otp_provider", "KEYCLOAK"),
                    events.sent.get(0).details());
            assertTrue(events.currentDetails.isEmpty());
            assertNoCodeIn(events);
        }

        @Test
        @DisplayName("A Sendery rejection falls back to SMTP with the same code")
        void senderyFallback() throws EmailException {
            config.put(EmailConstants.EMAIL_PROVIDER_TYPE, "SENDERY");
            config.put(EmailConstants.SENDERY_API_KEY, "test-key");
            config.put(EmailConstants.SENDERY_TEMPLATE_KEY, "login-code");
            config.put(EmailConstants.ENABLE_FALLBACK, "true");
            try (var providers = mockConstruction(SenderyEmailSender.class, (sender, construction) ->
                    doThrow(new EmailException("Sendery API returned HTTP 422")).when(sender).sendEmail(any()))) {
                authenticator.authenticate(context);

                assertEquals(1, providers.constructed().size());
                verify(providers.constructed().getFirst()).sendEmail(argThat((EmailMessage message) ->
                        emailedCode.equals(message.getTemplateData().get("code"))));
                assertEquals(1, events.sent.size());
                assertEquals("KEYCLOAK", events.sent.getFirst().details().get(EmailOtpEvent.PROVIDER_DETAIL));
                assertNoCodeIn(events);
            }
        }

        @Test
        @DisplayName("Reloading the form sends no email and records nothing")
        void reload() {
            authenticator.authenticate(context);
            authenticator.authenticate(context);

            assertEquals(1, events.sent.size());
        }

        @Test
        @DisplayName("A resend is recorded once, as a resend")
        void resent() {
            authenticator.authenticate(context);
            endCooldown();
            submit("resend", "true");
            authenticator.action(context);

            assertEquals(2, events.sent.size());
            assertAction(EmailOtpEvent.EMAIL_OTP_RESENT, EventType.SEND_VERIFY_EMAIL, null, events.sent.get(1));
        }

        @Test
        @DisplayName("A resend refused by the cooldown records nothing")
        void resendDuringCooldown() {
            authenticator.authenticate(context);
            submit("resend", "true");
            authenticator.action(context);

            assertEquals(1, events.sent.size());
        }

        @Test
        @DisplayName("A failed email is recorded as an error, not as sent")
        void sendError() throws EmailException {
            doThrow(new EmailException("smtp down")).when(smtp).send(anyString(), anyList(), anyString(), anyMap());

            authenticator.authenticate(context);

            assertEquals(1, events.sent.size());
            assertAction(EmailOtpEvent.EMAIL_OTP_SEND_ERROR, EventType.SEND_VERIFY_EMAIL_ERROR, "email_send_failed",
                    events.sent.get(0));
        }

        @Test
        @DisplayName("A provider with missing settings still fails the login, but is recorded")
        void misconfiguredProvider() {
            config.put(EmailConstants.EMAIL_PROVIDER_TYPE, "SENDGRID");

            assertThrows(IllegalArgumentException.class, () -> authenticator.authenticate(context));

            assertEquals(1, events.sent.size());
            assertAction(EmailOtpEvent.EMAIL_OTP_SEND_ERROR, EventType.SEND_VERIFY_EMAIL_ERROR, "email_send_failed",
                    events.sent.get(0));
            assertEquals("SENDGRID", events.sent.get(0).details().get(EmailOtpEvent.PROVIDER_DETAIL));
        }

        @Test
        @DisplayName("Simulation mode sends no email, so none is recorded")
        void simulation() {
            config.put(EmailConstants.SIMULATION_MODE, "true");

            authenticator.authenticate(context);

            assertTrue(events.sent.isEmpty());
        }

        @Test
        @DisplayName("A wrong code marks the login error Keycloak already gets")
        void invalid() {
            authenticator.authenticate(context);
            submit(EmailConstants.CODE, "wrong");
            authenticator.action(context);

            assertEquals(2, events.sent.size());
            assertAction(EmailOtpEvent.EMAIL_OTP_INVALID, EventType.LOGIN_ERROR, "invalid_user_credentials",
                    events.sent.get(1));
            assertNoCodeIn(events);
        }

        @Test
        @DisplayName("An expired code marks the login error Keycloak already gets")
        void expired() {
            authenticator.authenticate(context);
            notes.put(EmailConstants.CODE_TTL, "0");
            submit(EmailConstants.CODE, emailedCode);
            authenticator.action(context);

            assertEquals(2, events.sent.size());
            assertAction(EmailOtpEvent.EMAIL_OTP_EXPIRED, EventType.LOGIN_ERROR, "expired_code", events.sent.get(1));
            assertNoCodeIn(events);
        }

        @Test
        @DisplayName("Events carry the username as typed, like Keycloak's own login events")
        void typedUsername() {
            notes.put(AbstractUsernameFormAuthenticator.ATTEMPTED_USERNAME, "alice@example.com");
            authenticator.authenticate(context);
            submit(EmailConstants.CODE, "wrong");
            authenticator.action(context);
            notes.put(EmailConstants.CODE_TTL, "0");
            authenticator.action(context);

            assertEquals(3, events.sent.size());
            events.sent.forEach(event -> assertEquals("alice@example.com", event.details().get("username")));
        }

        @Test
        @DisplayName("A correct code marks the login event instead of sending a second success")
        void verified() {
            authenticator.authenticate(context);
            submit(EmailConstants.CODE, emailedCode);
            authenticator.action(context);

            verify(context).success("otp");
            assertEquals(1, events.sent.size());
            assertEquals(Map.of("email_otp_event", "EMAIL_OTP_VERIFIED"), events.currentDetails);
        }
    }

    @Nested
    @DisplayName("Enrolment")
    class Enrolment {

        private final RecordedEvents events = new RecordedEvents(EventType.CUSTOM_REQUIRED_ACTION);
        private final RequiredActionContext context = mock(RequiredActionContext.class);
        private final EmailAuthenticatorRequiredAction action = new EmailAuthenticatorRequiredAction();

        @BeforeEach
        void setUp() {
            when(context.getEvent()).thenReturn(events.current);
            when(context.getHttpRequest()).thenReturn(httpRequest);
            when(context.getSession()).thenReturn(keycloakSession);
            when(context.getAuthenticationSession()).thenReturn(authSession);
            when(context.getRealm()).thenReturn(realm);
            when(context.getUser()).thenReturn(user);
            when(context.form()).thenReturn(form);
            SubjectCredentialManager credentials = mock(SubjectCredentialManager.class);
            when(credentials.getStoredCredentialsByTypeStream(anyString())).thenAnswer(inv -> Stream.empty());
            when(user.credentialManager()).thenReturn(credentials);

            AuthenticationFlowModel flow = new AuthenticationFlowModel();
            flow.setId("flow");
            AuthenticationExecutionModel execution = new AuthenticationExecutionModel();
            execution.setAuthenticator(EmailAuthenticatorFormFactory.PROVIDER_ID);
            execution.setAuthenticatorConfig("config");
            AuthenticatorConfigModel model = new AuthenticatorConfigModel();
            model.setConfig(config);
            when(realm.getAuthenticationFlowsStream()).thenAnswer(inv -> Stream.of(flow));
            when(realm.getAuthenticationExecutionsStream("flow")).thenAnswer(inv -> Stream.of(execution));
            when(realm.getAuthenticatorConfigById("config")).thenReturn(model);
        }

        @Test
        @DisplayName("Sending, resending, a wrong, an expired and a correct code are all recorded")
        void wholeFlow() {
            action.processAction(context);
            endCooldown();
            submit("resend", "true");
            action.processAction(context);
            submit(EmailConstants.CODE, "wrong");
            action.processAction(context);
            notes.put(EmailAuthenticatorRequiredAction.SETUP_CODE_EXPIRES_AT, "0");
            submit(EmailConstants.CODE, emailedCode);
            action.processAction(context);

            assertEquals(4, events.sent.size());
            assertAction(EmailOtpEvent.EMAIL_OTP_SENT, EventType.SEND_VERIFY_EMAIL, null, events.sent.get(0));
            assertAction(EmailOtpEvent.EMAIL_OTP_RESENT, EventType.SEND_VERIFY_EMAIL, null, events.sent.get(1));
            assertAction(EmailOtpEvent.EMAIL_OTP_INVALID, EventType.CUSTOM_REQUIRED_ACTION_ERROR,
                    "invalid_user_credentials", events.sent.get(2));
            assertAction(EmailOtpEvent.EMAIL_OTP_EXPIRED, EventType.CUSTOM_REQUIRED_ACTION_ERROR, "expired_code",
                    events.sent.get(3));
            assertNoCodeIn(events);

            endCooldown();
            formData.clear();
            action.processAction(context);
            submit(EmailConstants.CODE, emailedCode);
            action.processAction(context);

            verify(context).success();
            assertEquals(5, events.sent.size());
            assertEquals(Map.of("email_otp_event", "EMAIL_OTP_VERIFIED"), events.currentDetails);
        }

        @Test
        @DisplayName("A failing provider covered by the SMTP fallback is recorded as sent, by the provider that sent it")
        void fallback() {
            config.putAll(Map.of(EmailConstants.EMAIL_PROVIDER_TYPE, "AWS_SES", "awsSesRegion", "invalid region",
                    "awsAccessKeyId", "x", "awsSecretAccessKey", "x", "awsSesFromEmail", "x@example.com"));

            action.processAction(context);

            assertEquals(1, events.sent.size());
            assertAction(EmailOtpEvent.EMAIL_OTP_SENT, EventType.SEND_VERIFY_EMAIL, null, events.sent.get(0));
            assertEquals("KEYCLOAK", events.sent.get(0).details().get(EmailOtpEvent.PROVIDER_DETAIL));
        }

        @Test
        @DisplayName("A failed email is recorded as an error")
        void sendError() throws EmailException {
            doThrow(new EmailException("smtp down")).when(smtp).send(anyString(), anyList(), anyString(), anyMap());

            action.processAction(context);

            assertEquals(1, events.sent.size());
            assertAction(EmailOtpEvent.EMAIL_OTP_SEND_ERROR, EventType.SEND_VERIFY_EMAIL_ERROR, "email_send_failed",
                    events.sent.get(0));
        }
    }
}
