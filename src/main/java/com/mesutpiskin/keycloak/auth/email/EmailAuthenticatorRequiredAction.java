package com.mesutpiskin.keycloak.auth.email;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jboss.logging.Logger;
import org.keycloak.authentication.CredentialRegistrator;
import org.keycloak.authentication.InitiatedActionSupport;
import org.keycloak.authentication.RequiredActionContext;
import org.keycloak.authentication.RequiredActionProvider;
import org.keycloak.common.util.SecretGenerator;
import org.keycloak.email.EmailException;
import org.keycloak.models.AuthenticationExecutionModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.sessions.AuthenticationSessionModel;

import com.mesutpiskin.keycloak.auth.email.model.EmailMessage;
import com.mesutpiskin.keycloak.auth.email.model.EmailProviderType;
import com.mesutpiskin.keycloak.auth.email.service.EmailSender;
import com.mesutpiskin.keycloak.auth.email.service.EmailSenderFactory;
import com.mesutpiskin.keycloak.auth.email.service.impl.KeycloakEmailSender;

import org.keycloak.models.AuthenticatorConfigModel;

import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;

public class EmailAuthenticatorRequiredAction implements RequiredActionProvider, CredentialRegistrator {

    public static final String PROVIDER_ID = "email-authenticator-setup";
    private static final String SETUP_TEMPLATE = "email-authenticator-setup-form.ftl";
    private static final String VERIFY_TEMPLATE = "email-authenticator-setup-verify-form.ftl";
    private static final Logger logger = Logger.getLogger(EmailAuthenticatorRequiredAction.class);

    // Not the notes of the login step: a code sent for login, possibly to an address
    // changed since, must not count as proof of the address being enrolled.
    // Package-private for tests.
    static final String SETUP_CODE = "emailSetupCode";
    static final String SETUP_CODE_EXPIRES_AT = "emailSetupCodeExpiresAt";
    static final String SETUP_RESEND_AVAILABLE_AFTER = "emailSetupCodeResendAvailableAfter";
    private static final String SETUP_CODE_ATTEMPTS = "emailSetupCodeAttempts";

    private enum CodeValidationResult {
        VALID, EXPIRED, INVALID, MISSING
    }

    @Override
    public InitiatedActionSupport initiatedActionSupport() {
        return InitiatedActionSupport.SUPPORTED;
    }

    @Override
    public void evaluateTriggers(RequiredActionContext context) {
        // No automatic trigger. Enrolment is voluntary via the account console;
        // admins who want to force enrolment can add the
        // 'email-authenticator-setup' required action manually, or use the
        // 'Email OTP (No Enrollment)' authenticator to skip enrolment entirely
        // for users with an email address.
    }

    @Override
    public void requiredActionChallenge(RequiredActionContext context) {
        UserModel user = context.getUser();
        if (userMissingEmail(user)) {
            context.challenge(context.form()
                    .setError("email-authenticator-setup-missing-email")
                    .createForm(SETUP_TEMPLATE));
            return;
        }

        // When the email is already verified, Keycloak has already proven the
        // user controls the mailbox, so the setup verification code is redundant.
        // If the admin opted in, enrol silently without sending a code.
        boolean autoEnrolIfEmailVerified = Boolean.parseBoolean(
                findAuthenticatorConfig(context).get(EmailConstants.AUTO_ENROL_IF_EMAIL_VERIFIED));
        if (autoEnrolIfEmailVerified && user.isEmailVerified()) {
            if (hasExistingCredential(user)) {
                user.removeRequiredAction(PROVIDER_ID);
                context.success();
            } else if (persistCredentialAndComplete(context, user)) {
                logger.infof("Auto-enrolled user %s for Email 2FA (email already verified, setup code skipped)",
                        user.getUsername());
            }
            return;
        }

        context.challenge(context.form().createForm(SETUP_TEMPLATE));
    }

    /**
     * Creates and stores the email-authenticator credential for the user, then
     * completes the required action. On persistence failure, re-challenges with
     * the setup form and returns {@code false} so callers can stop early.
     */
    private boolean persistCredentialAndComplete(RequiredActionContext context, UserModel user) {
        EmailAuthenticatorCredentialModel credential = EmailAuthenticatorCredentialModel.create();
        credential.setUserLabel(user.getEmail());
        try {
            user.credentialManager().createStoredCredential(credential);
        } catch (RuntimeException ex) {
            logger.errorf(ex, "Failed to persist email authenticator credential for user %s", user.getId());
            context.challenge(context.form()
                    .setError("email-authenticator-setup-error")
                    .createForm(SETUP_TEMPLATE));
            return false;
        }
        user.removeRequiredAction(PROVIDER_ID);
        context.success();
        return true;
    }

    @Override
    public void processAction(RequiredActionContext context) {
        UserModel user = context.getUser();
        AuthenticationSessionModel session = context.getAuthenticationSession();
        MultivaluedMap<String, String> formData = context.getHttpRequest().getDecodedFormParameters();

        // Handle cancel
        if (formData.containsKey("cancel") || formData.containsKey("cancel-aia")) {
            if (formData.containsKey("cancel") || session.getAuthNote(SETUP_CODE) != null) {
                // Only the verify form has "cancel" — it goes back to the setup form, also
                // when the code is already gone (expired, too many attempts, cooldown)
                resetSetupCode(session);
                requiredActionChallenge(context);
                return;
            }
            // No OTP sent yet — handle cancel-aia for app-initiated actions
            if (formData.containsKey("cancel-aia") && isAppInitiatedAction(context)) {
                if (!cancelLogin(context)) {
                    context.failure();
                }
            } else {
                context.challenge(context.form()
                        .setError("email-authenticator-setup-cancelled")
                        .createForm(SETUP_TEMPLATE));
            }
            return;
        }

        // Handle resend
        if (formData.containsKey("resend")) {
            if (challengeIfCoolingDown(context)) {
                return;
            }
            resetSetupCode(session);
            generateAndSendSetupCode(context, true);
            return;
        }

        // Phase 1: OTP not yet sent — user clicked "Enable Email Authenticator"
        if (session.getAuthNote(SETUP_CODE) == null) {
            if (userMissingEmail(user)) {
                context.challenge(context.form()
                        .setError("email-authenticator-setup-missing-email")
                        .createForm(SETUP_TEMPLATE));
                return;
            }

            if (hasExistingCredential(user)) {
                user.removeRequiredAction(PROVIDER_ID);
                context.success();
                return;
            }

            generateAndSendSetupCode(context, false);
            return;
        }

        // Phase 2: OTP was sent — user is submitting the code
        String submittedRaw = formData.getFirst(EmailConstants.CODE);
        String submittedCode = submittedRaw == null ? null : submittedRaw.strip();

        CodeValidationResult result = isValidSetupCode(session, submittedCode);
        switch (result) {
            case VALID:
                resetSetupCode(session);
                EmailOtpEvent.verified(context.getEvent());
                session.removeAuthNote(SETUP_RESEND_AVAILABLE_AFTER);
                persistCredentialAndComplete(context, user);
                break;
            case EXPIRED:
                EmailOtpEvent.expired(context.getEvent(), session, user);
                resetSetupCode(session);
                challengeVerifyForm(context, Messages.EXPIRED_CODE);
                break;
            case MISSING:
                challengeVerifyForm(context, Messages.MISSING_CODE);
                break;
            case INVALID:
                EmailOtpEvent.invalid(context.getEvent(), session, user);
                Map<String, String> configMap = findAuthenticatorConfig(context);
                int maxAttempts = resolvePositiveInt(configMap, EmailConstants.MAX_ATTEMPTS,
                        EmailConstants.DEFAULT_MAX_ATTEMPTS);
                int attempts = incrementAttempts(session);
                if (attempts >= maxAttempts) {
                    resetSetupCode(session);
                    challengeVerifyForm(context, Messages.TOO_MANY_ATTEMPTS);
                } else {
                    challengeVerifyForm(context, Messages.INVALID_CODE);
                }
                break;
        }
    }

    @Override
    public void close() {
        // No resources to close
    }

    @Override
    public String getCredentialType(KeycloakSession session, AuthenticationSessionModel authenticationSessionModel) {
        return EmailAuthenticatorCredentialModel.TYPE_ID;
    }

    /**
     * Shows the verification form with a "please wait" message while the resend
     * cooldown is running.
     *
     * @return whether it is running, i.e. no email may be sent now
     */
    private boolean challengeIfCoolingDown(RequiredActionContext context) {
        Long remainingSeconds = getRemainingCooldownSeconds(context.getAuthenticationSession());
        if (remainingSeconds == null || remainingSeconds <= 0L) {
            return false;
        }
        challengeVerifyForm(context, Messages.RESEND_COOLDOWN, remainingSeconds);
        return true;
    }

    private void generateAndSendSetupCode(RequiredActionContext context, boolean resend) {
        // Not only on resend: the code can be gone while the cooldown is still
        // running, e.g. after a cancel or too many attempts.
        if (challengeIfCoolingDown(context)) {
            return;
        }

        AuthenticationSessionModel session = context.getAuthenticationSession();
        UserModel user = context.getUser();
        KeycloakSession keycloakSession = context.getSession();
        RealmModel realm = context.getRealm();

        Map<String, String> configMap = findAuthenticatorConfig(context);

        int length = resolvePositiveInt(configMap, EmailConstants.CODE_LENGTH, EmailConstants.DEFAULT_LENGTH);
        int ttl = resolvePositiveInt(configMap, EmailConstants.CODE_TTL, EmailConstants.DEFAULT_TTL);
        int resendCooldown = resolvePositiveInt(configMap, EmailConstants.RESEND_COOLDOWN,
                EmailConstants.DEFAULT_RESEND_COOLDOWN);

        String code = SecretGenerator.getInstance().randomString(length, SecretGenerator.DIGITS);

        if (Boolean.parseBoolean(configMap.get(EmailConstants.SIMULATION_MODE))) {
            logger.infof("***** SIMULATION MODE ***** Setup verification code for user %s is: %s",
                    user.getUsername(), code);
        } else {
            EmailProviderType providerType = EmailProviderType.fromString(configMap.getOrDefault(
                    EmailConstants.EMAIL_PROVIDER_TYPE, EmailConstants.DEFAULT_EMAIL_PROVIDER));
            EmailProviderType usedProvider;
            try {
                Map<String, Object> templateData = new HashMap<>();
                templateData.put("username", user.getUsername());
                templateData.put("code", code);
                templateData.put("ttl", ttl);

                String realmName = realm.getDisplayName() != null ? realm.getDisplayName() : realm.getName();

                EmailMessage message = EmailMessage.builder()
                        .to(user.getEmail())
                        .subject(realmName + " access code")
                        .templateData(templateData)
                        .build();

                usedProvider = sendEmail(message, providerType, configMap, keycloakSession, realm, user);
            } catch (EmailException e) {
                logger.errorf(e, "Failed to send setup verification email for user %s", user.getId());
                EmailOtpEvent.sendFailed(context.getEvent(), session, user, providerType);
                context.challenge(context.form()
                        .setError("email-authenticator-setup-send-error")
                        .createForm(SETUP_TEMPLATE));
                return;
            } catch (RuntimeException e) {
                // e.g. a provider with missing settings: still fails the action, but leaves a trace
                EmailOtpEvent.sendFailed(context.getEvent(), session, user, providerType);
                throw e;
            }
            EmailOtpEvent.sent(context.getEvent(), session, user, usedProvider, resend);
        }

        long now = System.currentTimeMillis();
        session.setAuthNote(SETUP_CODE, OtpHashUtils.hash(code));
        session.setAuthNote(SETUP_CODE_EXPIRES_AT, Long.toString(now + (ttl * 1000L)));
        session.setAuthNote(SETUP_RESEND_AVAILABLE_AFTER, Long.toString(now + (resendCooldown * 1000L)));

        challengeVerifyForm(context, null);
    }

    /** Sends {@code message} and returns the provider that accepted it. */
    private EmailProviderType sendEmail(EmailMessage message, EmailProviderType providerType,
            Map<String, String> configMap, KeycloakSession session, RealmModel realm, UserModel user)
            throws EmailException {
        try {
            EmailSender emailSender = EmailSenderFactory.createEmailSender(
                    providerType, configMap, session, realm, user);
            emailSender.sendEmail(message);
            logger.infof("Setup verification email accepted by %s for %s",
                    emailSender.getProviderName(), user.getEmail());
            return providerType;
        } catch (EmailException e) {
            boolean fallbackEnabled = EmailSenderFactory.isFallbackEnabled(configMap);
            if (fallbackEnabled && providerType != EmailProviderType.KEYCLOAK) {
                logger.warnf(e, "Primary email provider (%s) failed for setup, falling back to Keycloak SMTP",
                        providerType.getDisplayName());
                EmailSender fallbackSender = new KeycloakEmailSender(session, realm, user);
                fallbackSender.sendEmail(message);
                logger.infof("Setup verification email sent via fallback Keycloak SMTP to %s", user.getEmail());
                return EmailProviderType.KEYCLOAK;
            } else {
                throw e;
            }
        }
    }

    /**
     * Finds the Email OTP configuration enrolment uses (email provider, OTP
     * policy, auto-enrol). Executions users enrol for are preferred, because only
     * their configuration carries the enrolment settings. A no-enrollment
     * execution is used only when the realm has no other, so its email provider
     * settings still apply, for example after {@link SkipSetupMigration} has
     * switched the realm's only Email OTP execution.
     */
    // Package-private for tests.
    Map<String, String> findAuthenticatorConfig(RequiredActionContext context) {
        RealmModel realm = context.getRealm();

        List<AuthenticationExecutionModel> executions = realm.getAuthenticationFlowsStream()
                .flatMap(flow -> realm.getAuthenticationExecutionsStream(flow.getId()))
                .filter(exec -> AbstractEmailAuthenticatorFormFactory.isEmailAuthenticator(exec.getAuthenticator()))
                .toList();

        return executions.stream()
                .filter(exec -> AbstractEmailAuthenticatorFormFactory.isEnrolmentCapable(exec.getAuthenticator()))
                .findFirst()
                .or(() -> executions.stream().findFirst())
                .map(exec -> {
                    String configId = exec.getAuthenticatorConfig();
                    if (configId != null) {
                        AuthenticatorConfigModel config = realm.getAuthenticatorConfigById(configId);
                        if (config != null && config.getConfig() != null) {
                            return config.getConfig();
                        }
                    }
                    return Map.<String, String>of();
                })
                .orElse(Map.of());
    }

    private int resolvePositiveInt(Map<String, String> configValues, String key, int defaultValue) {
        String raw = configValues.get(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            if (parsed <= 0) {
                logger.warnf("Configuration value for %s was non-positive ('%s'); falling back to default %d",
                        key, raw, defaultValue);
                return defaultValue;
            }
            return parsed;
        } catch (NumberFormatException ex) {
            logger.warnf("Configuration value for %s was invalid ('%s'); falling back to default %d",
                    key, raw, defaultValue);
            return defaultValue;
        }
    }

    private void challengeVerifyForm(RequiredActionContext context, String error, Object... errorParams) {
        AuthenticationSessionModel session = context.getAuthenticationSession();
        var form = context.form();

        Long remaining = getRemainingCooldownSeconds(session);
        if (remaining != null && remaining > 0L) {
            form.setAttribute("resendAvailableInSeconds", remaining);
        }

        Map<String, String> configMap = findAuthenticatorConfig(context);
        int codeLength = resolvePositiveInt(configMap, EmailConstants.CODE_LENGTH, EmailConstants.DEFAULT_LENGTH);
        form.setAttribute("codeLength", codeLength);
        EmailMasking.applyToForm(form, context.getUser(), configMap);
        if (session.getAuthNote(SETUP_CODE) == null) {
            // No code to enter until a new one is sent
            form.setAttribute("maxAttemptsReached", true);
        }

        if (error != null) {
            form.setError(error, errorParams);
        }

        Response response = form.createForm(VERIFY_TEMPLATE);
        context.challenge(response);
    }

    /**
     * Drops the current code. The resend cooldown stays: it limits how often an
     * email is sent, whatever happened to the code.
     */
    private void resetSetupCode(AuthenticationSessionModel session) {
        session.removeAuthNote(SETUP_CODE);
        session.removeAuthNote(SETUP_CODE_EXPIRES_AT);
        session.removeAuthNote(SETUP_CODE_ATTEMPTS);
    }

    private int incrementAttempts(AuthenticationSessionModel session) {
        String raw = session.getAuthNote(SETUP_CODE_ATTEMPTS);
        int attempts = 1;
        if (raw != null) {
            try {
                attempts = Integer.parseInt(raw) + 1;
            } catch (NumberFormatException ignored) {
                // corrupt value, start over
            }
        }
        session.setAuthNote(SETUP_CODE_ATTEMPTS, Integer.toString(attempts));
        return attempts;
    }

    private CodeValidationResult isValidSetupCode(AuthenticationSessionModel session, String submittedCode) {
        String storedCode = session.getAuthNote(SETUP_CODE);
        String ttlNote = session.getAuthNote(SETUP_CODE_EXPIRES_AT);

        if (storedCode == null || ttlNote == null) {
            return CodeValidationResult.MISSING;
        }

        if (submittedCode == null || submittedCode.isEmpty()) {
            return CodeValidationResult.MISSING;
        }

        long expiresAt;
        try {
            expiresAt = Long.parseLong(ttlNote);
        } catch (NumberFormatException ex) {
            logger.warnf("Invalid TTL value '%s' in setup verification; treating as expired", ttlNote);
            return CodeValidationResult.EXPIRED;
        }

        if (expiresAt < System.currentTimeMillis()) {
            return CodeValidationResult.EXPIRED;
        }

        if (OtpHashUtils.matches(submittedCode, storedCode)) {
            return CodeValidationResult.VALID;
        }

        return CodeValidationResult.INVALID;
    }

    private Long getRemainingCooldownSeconds(AuthenticationSessionModel session) {
        String rawResendAfter = session.getAuthNote(SETUP_RESEND_AVAILABLE_AFTER);
        if (rawResendAfter == null) {
            return null;
        }
        try {
            long resendAt = Long.parseLong(rawResendAfter);
            long remainingMillis = resendAt - System.currentTimeMillis();
            return Math.max(0L, (remainingMillis + EmailConstants.MILLIS_ROUNDING_OFFSET) / 1000L);
        } catch (NumberFormatException ex) {
            logger.warnf("Invalid resend availability timestamp '%s'; allowing resend", rawResendAfter);
            session.removeAuthNote(SETUP_RESEND_AVAILABLE_AFTER);
            return null;
        }
    }

    private boolean hasExistingCredential(UserModel user) {
        return user.credentialManager()
                .getStoredCredentialsByTypeStream(EmailAuthenticatorCredentialModel.TYPE_ID)
                .findAny()
                .isPresent();
    }

    private boolean userMissingEmail(UserModel user) {
        return user.getEmail() == null || user.getEmail().isBlank();
    }

    private boolean isAppInitiatedAction(RequiredActionContext context) {
        try {
            Method method = context.getClass().getMethod("isAppInitiatedAction");
            Object result = method.invoke(context);
            return result instanceof Boolean b && b;
        } catch (ReflectiveOperationException ex) {
            logger.debugf("RequiredActionContext.isAppInitiatedAction unavailable: %s", ex.getMessage());
            return false;
        }
    }

    private boolean cancelLogin(RequiredActionContext context) {
        try {
            Method method = context.getClass().getMethod("cancelLogin");
            method.invoke(context);
            return true;
        } catch (ReflectiveOperationException ex) {
            logger.debugf("RequiredActionContext.cancelLogin unavailable: %s", ex.getMessage());
            return false;
        }
    }

    private static final class Messages {
        static final String RESEND_COOLDOWN = "email-authenticator-resend-cooldown";
        static final String EXPIRED_CODE = "email-authenticator-setup-code-expired";
        static final String INVALID_CODE = "email-authenticator-setup-code-invalid";
        static final String MISSING_CODE = "email-authenticator-setup-code-missing";
        static final String TOO_MANY_ATTEMPTS = "email-authenticator-setup-too-many-attempts";
    }
}
