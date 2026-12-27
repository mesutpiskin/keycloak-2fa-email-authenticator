package com.mesutpiskin.keycloak.auth.email;

import com.mesutpiskin.keycloak.auth.email.model.EmailProviderType;
import org.keycloak.authentication.authenticators.browser.AbstractUsernameFormAuthenticator;
import org.keycloak.events.Details;
import org.keycloak.events.Errors;
import org.keycloak.events.EventBuilder;
import org.keycloak.events.EventType;
import org.keycloak.models.UserModel;
import org.keycloak.sessions.AuthenticationSessionModel;

/**
 * The Email OTP actions recorded in Keycloak's user events.
 * <p>
 * Keycloak's {@link EventType} is a closed enum, so an extension cannot add
 * event types of its own. Each action is therefore recorded on a native event
 * type, and the {@value #DETAIL} detail names the action:
 * </p>
 * <ul>
 * <li>{@link #EMAIL_OTP_SENT}, {@link #EMAIL_OTP_RESENT}:
 * {@code SEND_VERIFY_EMAIL}</li>
 * <li>{@link #EMAIL_OTP_SEND_ERROR}: {@code SEND_VERIFY_EMAIL_ERROR}</li>
 * <li>{@link #EMAIL_OTP_INVALID}, {@link #EMAIL_OTP_EXPIRED}: the error variant
 * of the current event, e.g. {@code LOGIN_ERROR}</li>
 * <li>{@link #EMAIL_OTP_VERIFIED}: no event of its own, because any success
 * event sent here would read as a second login or a verified mailbox. The detail
 * is added to the event Keycloak sends when the step completes.</li>
 * </ul>
 * <p>
 * The one-time code must never be passed to this class. Provider error messages
 * are left out too, since they can quote the provider's response; they are in
 * the server log.
 * </p>
 */
enum EmailOtpEvent {

    EMAIL_OTP_SENT,
    EMAIL_OTP_RESENT,
    EMAIL_OTP_SEND_ERROR,
    EMAIL_OTP_VERIFIED,
    EMAIL_OTP_INVALID,
    EMAIL_OTP_EXPIRED;

    /** Event detail holding the name of the Email OTP action. */
    static final String DETAIL = "email_otp_event";

    /** Event detail holding the {@link EmailProviderType} used for the email. */
    static final String PROVIDER_DETAIL = "email_otp_provider";

    /**
     * Records that {@code provider} accepted an email with a code.
     *
     * @param resend whether the user asked for a new code
     */
    static void sent(EventBuilder current, AuthenticationSessionModel authSession, UserModel user,
            EmailProviderType provider, boolean resend) {
        sendEvent(resend ? EMAIL_OTP_RESENT : EMAIL_OTP_SENT, current, authSession, user, provider).success();
    }

    /**
     * Records that an email with a code could not be sent.
     *
     * @param provider the configured provider, even when the fallback failed too
     */
    static void sendFailed(EventBuilder current, AuthenticationSessionModel authSession, UserModel user,
            EmailProviderType provider) {
        sendEvent(EMAIL_OTP_SEND_ERROR, current, authSession, user, provider).error(Errors.EMAIL_SEND_FAILED);
    }

    /** Records a wrong code. */
    static void invalid(EventBuilder current, AuthenticationSessionModel authSession, UserModel user) {
        event(EMAIL_OTP_INVALID, current, authSession, user).error(Errors.INVALID_USER_CREDENTIALS);
    }

    /** Records a code submitted after its time-to-live. */
    static void expired(EventBuilder current, AuthenticationSessionModel authSession, UserModel user) {
        event(EMAIL_OTP_EXPIRED, current, authSession, user).error(Errors.EXPIRED_CODE);
    }

    /** Marks the current event, which Keycloak sends itself, as verified by email code. */
    static void verified(EventBuilder current) {
        current.detail(DETAIL, EMAIL_OTP_VERIFIED.name());
    }

    private static EventBuilder sendEvent(EmailOtpEvent action, EventBuilder current,
            AuthenticationSessionModel authSession, UserModel user, EmailProviderType provider) {
        return event(action, current, authSession, user)
                .event(EventType.SEND_VERIFY_EMAIL)
                .detail(Details.EMAIL, user.getEmail())
                // Also the ID of the user session, if the login completes.
                .detail(Details.CODE_ID, authSession.getParentSession().getId())
                .detail(PROVIDER_DETAIL, provider.name());
    }

    // Works on a clone: the current event is still needed for the login itself.
    private static EventBuilder event(EmailOtpEvent action, EventBuilder current,
            AuthenticationSessionModel authSession, UserModel user) {
        // What the user typed, e.g. an email address, as in Keycloak's own login events.
        String username = authSession.getAuthNote(AbstractUsernameFormAuthenticator.ATTEMPTED_USERNAME);
        return current.clone()
                .user(user)
                .detail(Details.USERNAME, username != null ? username : user.getUsername())
                .detail(DETAIL, action.name());
    }
}
