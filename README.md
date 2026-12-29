# Keycloak 2FA Email Authenticator

A Keycloak Authentication Provider for two-factor authentication (2FA) via email OTP. Supports Keycloak SMTP, SendGrid, AWS SES, Mailgun, and Sendery.

[![Maven Central](https://img.shields.io/maven-central/v/io.github.mesutpiskin/keycloak-2fa-email-authenticator.svg)](https://central.sonatype.com/artifact/io.github.mesutpiskin/keycloak-2fa-email-authenticator)
[![Java Version](https://img.shields.io/badge/Java-21-orange.svg)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-Apache%202.0-green.svg)](LICENSE)

## Documentation

Full documentation — installation, configuration, template customization, and contribution guide — is available at:

**https://mesutpiskin.github.io/keycloak-2fa-email-authenticator/**

## Highlights

- Email OTP login for Keycloak browser flows
- Configurable code length, TTL, resend cooldown, and max attempts
- Optional **masked email display** on the OTP form for better UX after the code is sent
- Multiple email delivery backends: Keycloak SMTP, SendGrid, AWS SES, Mailgun, and Sendery

## Related projects

Need OTP via SMS, Telegram, WhatsApp, or Signal? See the sibling project: **[keycloak-2fa-messaging-authenticator](https://github.com/mesutpiskin/keycloak-2fa-messaging-authenticator)** — same approach, different channel.

## Quick Start

The easiest way to get the JAR is via Maven Central. Use the version matching your Keycloak installation:

**Maven:**
```xml
<dependency>
  <groupId>io.github.mesutpiskin</groupId>
  <artifactId>keycloak-2fa-email-authenticator</artifactId>
  <version>26.3.0-KC26.6.1</version>
</dependency>
```

**Gradle:**
```groovy
implementation 'io.github.mesutpiskin:keycloak-2fa-email-authenticator:26.3.0-KC26.6.1'
```

> Version format: `<plugin-version>-KC<keycloak-version>` — all versions on [Maven Central](https://central.sonatype.com/artifact/io.github.mesutpiskin/keycloak-2fa-email-authenticator).

### Sendery

1. Sign up at [sendery.co](https://sendery.co/)
2. In Sendery, configure your sender and enable live sending for the project.
3. Create a template for direct API sending. Add a **Verification code** block and set **Verification code variable** to `code`. You can also use `{{ username }}` and `{{ ttl }}` (the code lifetime in seconds). You can change the subject, design and translations in Sendery without redeploying a Keycloak theme.
4. In Keycloak, select `SENDERY` as the **Email Provider** and save these settings.

| Setting | Configuration key | Value |
|---------|-------------------|-------|
| Sendery API Key | `senderyApiKey` | Project API key |
| Sendery Template Key | `senderyTemplateKey` | Published template key, e.g. `login-code` |
| Use Keycloak Locale for Sendery | `senderyUseUserLocale` | Off by default. Requires realm internationalization and a published translation for each exact language tag. |

Live delivery requires a live API key and live sending enabled on the project. When Sendery accepts a Sandbox request, Keycloak logs a warning and skips SMTP fallback.

See the [Sendery setup guide](website/docs/configuration/email-providers.mdx#sendery-setup) for live delivery, code retention and troubleshooting.

## Contributing

Contributions are welcome — bug reports, feature requests, translations, and pull requests. Please open an issue first for significant changes.

- [Contributing guide](CONTRIBUTING.md) — development setup, workflow, and pull request checklist
- [Code of Conduct](CODE_OF_CONDUCT.md)
- [Security policy](SECURITY.md) — report vulnerabilities privately, not as a public issue
- [Accessibility](ACCESSIBILITY.md) — goals, known limitations, and how to report a barrier
- [Keycloak compatibility](COMPATIBILITY.md) — which Keycloak versions each release supports

## Sponsor

This project is developed and maintained voluntarily.
If you'd like to support it, donations go to [KACUV](https://kacuv.org/en/) —
a non-profit supporting children in need.

[![Donate](https://img.shields.io/badge/Donate-KACUV-blue)](https://kacuv.org/en/)

## License

Licensed under the [Apache License 2.0](LICENSE).
