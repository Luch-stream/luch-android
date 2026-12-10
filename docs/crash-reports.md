# Crash reports

When the receiver crashes or a session fails on an error (no decoder, no sound), it keeps a short report on the TV:
what failed, the stack trace, the Android version, the TV model and the session's settings. No logs, no addresses,
no names. It gives the reports only to a sender that asks for them, which shows them to you and lets you file them as
an issue; nothing is sent anywhere by the receiver itself. Details: [PROTOCOL.md](../PROTOCOL.md), section 6.

A build made with a GlitchTip DSN (the APK on Releases is one) can also send reports and crashes to the developers: [build.md](build.md#reports-to-the-developers).
