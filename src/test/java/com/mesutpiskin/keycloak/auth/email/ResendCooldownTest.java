package com.mesutpiskin.keycloak.auth.email;

import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.keycloak.authentication.AuthenticationFlowContext;
import org.keycloak.authentication.RequiredActionContext;
import org.keycloak.email.EmailException;
import org.keycloak.email.EmailTemplateProvider;
import org.keycloak.events.EventBuilder;
import org.keycloak.forms.login.LoginFormsProvider;
import org.keycloak.http.HttpRequest;
import org.keycloak.models.AuthenticationExecutionModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.SubjectCredentialManager;
import org.keycloak.models.UserModel;
import org.keycloak.sessions.AuthenticationSessionModel;
import org.keycloak.sessions.RootAuthenticationSessionModel;
import org.mockito.Answers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** No path may send a second email before the resend cooldown ends. */
@DisplayName("Resend cooldown and stored code")
class ResendCooldownTest {

    private final Map<String, String> notes = new HashMap<>();
    private final MultivaluedHashMap<String, String> formData = new MultivaluedHashMap<>();
    private final HttpRequest httpRequest = mock(HttpRequest.class);
    private final KeycloakSession keycloakSession = mock(KeycloakSession.class);
    private final EmailTemplateProvider smtp = mock(EmailTemplateProvider.class);
    private final AuthenticationSessionModel authSession = mock(AuthenticationSessionModel.class);
    private final RealmModel realm = mock(RealmModel.class);
    private final UserModel user = mock(UserModel.class);
    private final LoginFormsProvider form = mock(LoginFormsProvider.class, Answers.RETURNS_SELF);
    private final List<String> emailedCodes = new ArrayList<>();

    @BeforeEach
    void setUp() throws EmailException {
        when(httpRequest.getDecodedFormParameters()).thenReturn(formData);
        when(keycloakSession.getProvider(EmailTemplateProvider.class)).thenReturn(smtp);
        doAnswer(inv -> emailedCodes.add((String) inv.<Map<String, Object>>getArgument(3).get("code")))
                .when(smtp).send(anyString(), anyList(), anyString(), anyMap());
        when(authSession.getAuthNote(anyString())).thenAnswer(inv -> notes.get(inv.<String>getArgument(0)));
        doAnswer(inv -> notes.put(inv.getArgument(0), inv.getArgument(1)))
                .when(authSession).setAuthNote(anyString(), anyString());
        doAnswer(inv -> notes.remove(inv.<String>getArgument(0))).when(authSession).removeAuthNote(anyString());
        when(realm.getName()).thenReturn("test");
        RootAuthenticationSessionModel root = mock(RootAuthenticationSessionModel.class);
        when(authSession.getParentSession()).thenReturn(root);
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

    private void assertWaiting(String codeNote) {
        assertEquals(1, emailedCodes.size(), "No second email during the cooldown");
        assertNull(notes.get(codeNote), "The old code must stay invalid");
        verify(form, atLeastOnce()).setError(eq("email-authenticator-resend-cooldown"), any());
    }

    @Nested
    @DisplayName("Login")
    class Login {

        private final AuthenticationFlowContext context = mock(AuthenticationFlowContext.class);
        private final EmailAuthenticatorForm authenticator = new EmailAuthenticatorFormTest.BfpTestableForm();

        @BeforeEach
        void setUp() {
            EventBuilder event = mock(EventBuilder.class, Answers.RETURNS_SELF);
            when(context.getEvent()).thenReturn(event);
            when(context.getHttpRequest()).thenReturn(httpRequest);
            when(context.getSession()).thenReturn(keycloakSession);
            when(context.getAuthenticationSession()).thenReturn(authSession);
            when(context.getRealm()).thenReturn(realm);
            when(context.getUser()).thenReturn(user);
            when(context.form()).thenReturn(form);
            AuthenticationExecutionModel execution = new AuthenticationExecutionModel();
            execution.setId("execution");
            when(context.getExecution()).thenReturn(execution);

            authenticator.authenticate(context);
            submit(EmailConstants.CODE, "wrong");
            for (int i = 0; i < EmailConstants.DEFAULT_MAX_ATTEMPTS; i++) {
                authenticator.action(context);
            }
            assertNull(notes.get(EmailConstants.CODE), "Too many attempts invalidate the code");
        }

        @Test
        @DisplayName("After too many attempts, resend waits for the cooldown")
        void resendAfterMaxAttempts() {
            submit("resend", "true");
            authenticator.action(context);
            assertWaiting(EmailConstants.CODE);

            endCooldown();
            authenticator.action(context);
            assertEquals(2, emailedCodes.size());
        }

        @Test
        @DisplayName("After too many attempts, submitting another code does not send an email")
        void submitAfterMaxAttempts() {
            authenticator.action(context);
            assertWaiting(EmailConstants.CODE);
        }

        @Test
        @DisplayName("After too many attempts, reloading the form does not send an email")
        void reloadAfterMaxAttempts() {
            authenticator.authenticate(context);
            assertWaiting(EmailConstants.CODE);
        }

        @Test
        @DisplayName("A correct code ends the cooldown, so a later step can send its own code")
        void successEndsCooldown() {
            endCooldown();
            submit("resend", "true");
            authenticator.action(context);
            submit(EmailConstants.CODE, emailedCodes.get(1));
            authenticator.action(context);

            verify(context).success("otp");
            assertNull(notes.get(EmailConstants.CODE_RESEND_AVAILABLE_AFTER));
        }
    }

    @Nested
    @DisplayName("Enrolment")
    class Enrolment {

        private final RequiredActionContext context = mock(RequiredActionContext.class);
        private final EmailAuthenticatorRequiredAction action = new EmailAuthenticatorRequiredAction();

        @BeforeEach
        void setUp() {
            EventBuilder event = mock(EventBuilder.class, Answers.RETURNS_SELF);
            when(context.getEvent()).thenReturn(event);
            when(context.getHttpRequest()).thenReturn(httpRequest);
            when(context.getSession()).thenReturn(keycloakSession);
            when(context.getAuthenticationSession()).thenReturn(authSession);
            when(context.getRealm()).thenReturn(realm);
            when(context.getUser()).thenReturn(user);
            when(context.form()).thenReturn(form);
            SubjectCredentialManager credentials = mock(SubjectCredentialManager.class);
            when(credentials.getStoredCredentialsByTypeStream(anyString())).thenAnswer(inv -> Stream.empty());
            when(user.credentialManager()).thenReturn(credentials);
            when(realm.getAuthenticationFlowsStream()).thenAnswer(inv -> Stream.empty());

            action.processAction(context);
        }

        @Test
        @DisplayName("Cancel and enable again waits for the cooldown")
        void cancelThenEnable() {
            submit("cancel", "true");
            action.processAction(context);
            formData.clear();
            action.processAction(context);
            assertWaiting(EmailAuthenticatorRequiredAction.SETUP_CODE);

            endCooldown();
            action.processAction(context);
            assertEquals(2, emailedCodes.size());
        }

        @Test
        @DisplayName("After too many attempts, neither resend nor another code sends an email")
        void maxAttempts() {
            submit(EmailConstants.CODE, "wrong");
            for (int i = 0; i <= EmailConstants.DEFAULT_MAX_ATTEMPTS; i++) {
                action.processAction(context);
            }
            assertWaiting(EmailAuthenticatorRequiredAction.SETUP_CODE);
            submit("resend", "true");
            action.processAction(context);
            assertWaiting(EmailAuthenticatorRequiredAction.SETUP_CODE);
        }

        @Test
        @DisplayName("Cancelling the wait form goes back to the setup form without an error")
        void cancelWhileWaiting() {
            submit("cancel", "true");
            action.processAction(context);
            formData.clear();
            action.processAction(context);
            assertWaiting(EmailAuthenticatorRequiredAction.SETUP_CODE);
            submit("cancel", "true");
            action.processAction(context);

            verify(form, never()).setError(eq("email-authenticator-setup-cancelled"));
            verify(form, times(2)).createForm("email-authenticator-setup-form.ftl");
        }

        @Test
        @DisplayName("After too many attempts, the form tells when a new code can be requested")
        void maxAttemptsExposesCooldown() {
            submit(EmailConstants.CODE, "wrong");
            for (int i = 0; i < EmailConstants.DEFAULT_MAX_ATTEMPTS; i++) {
                action.processAction(context);
            }

            verify(form).setAttribute("maxAttemptsReached", true);
            verify(form, times(1 + EmailConstants.DEFAULT_MAX_ATTEMPTS))
                    .setAttribute(eq("resendAvailableInSeconds"), any());
        }

        @Test
        @DisplayName("A code left over from the login step does not enrol the user")
        void loginCodeIsNotASetupCode() {
            notes.clear();
            notes.put(EmailConstants.CODE, OtpHashUtils.hash("123456"));
            notes.put(EmailConstants.CODE_TTL, Long.toString(System.currentTimeMillis() + 300_000));
            submit(EmailConstants.CODE, "123456");
            action.processAction(context);

            verify(context, never()).success();
            assertEquals(2, emailedCodes.size(), "Enrolment sends its own code");
        }

        @Test
        @DisplayName("Only the hash of the code is stored, and the emailed code is accepted")
        void hashedCode() {
            String code = emailedCodes.get(0);
            assertFalse(notes.containsValue(code), "The code must not be stored in plain text");
            assertEquals(OtpHashUtils.hash(code), notes.get(EmailAuthenticatorRequiredAction.SETUP_CODE));

            submit(EmailConstants.CODE, code);
            action.processAction(context);

            verify(context).success();
            assertTrue(notes.isEmpty());
        }

        @Test
        @DisplayName("The stored hash itself is not accepted as a code")
        void hashIsNotACode() {
            submit(EmailConstants.CODE, notes.get(EmailAuthenticatorRequiredAction.SETUP_CODE));
            action.processAction(context);

            verify(context, never()).success();
        }
    }
}
