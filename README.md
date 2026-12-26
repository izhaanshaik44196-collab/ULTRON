# ULTRON

ULTRON is an offline-first Android assistant starter project. It has a small deterministic rule engine, an educational reference set, a calculator, private notes and a research notebook, user-confirmed local reminders, optional offline speech, and explicit user-driven Android intents. It does **not** include a language model, and it does not claim to answer arbitrary questions like a general-purpose LLM.

## Privacy and permissions

The manifest has no `INTERNET` permission, no background service, and no boot receiver. No command, microphone recording, or file content is uploaded. Speech recognition is created only with Android's on-device recognizer on Android 12+ when the device reports that service is available. On other devices, ULTRON disables voice input and keeps text commands available. Speech output uses only an installed TTS voice marked as not requiring a network connection; otherwise speech output stays unavailable.

| Permission | Why it is used |
| --- | --- |
| `RECORD_AUDIO` | Requested only after the user taps **Activate voice**. Required for foreground on-device speech recognition. |
| `POST_NOTIFICATIONS` | Requested only after the user confirms scheduling a reminder, on Android 13+. Required to display reminder notifications. |

ULTRON does not request camera, contacts, SMS, call, storage, or accessibility permissions. The camera button launches Android's camera app via an intent. The file action opens Android's document picker and reads only the text document the user selects. No file is changed. App launches require explicit package approval in the app; launching an app does not grant ULTRON access to its contents.

Notes, research entries, approved package names, settings, reminders, and the rolling activity log are kept in private app preferences. The log records command and action events, but not command text or speech audio. **Erase data** asks for confirmation, cancels pending ULTRON reminders, and clears ULTRON's private data; it keeps one final audit entry confirming the erase. It does not delete other device files. Reminders are local inexact alarms and may be delayed by Android power management. They are not restored after a device reboot. Android can also suppress a notification if its permission is later revoked.

## Included commands and honest limitations

Try `help`, `time`, `date`, `calculate 12*(3+2)`, `teach physics`, `remember ...`, `notes`, `research: ...`, `remind me in 5 minutes to ...`, `reminders`, `cancel reminder <ID>`, `battery`, `open camera`, `open settings`, `approve app <package>`, `open approved <package>`, and `read file`.

The knowledge base is deliberately small and rule-based. ULTRON does not execute code, use a local LLM, control the touchscreen, make calls, send messages, access credentials, or change protected Android settings. Android controls the camera and system settings interfaces.

## Build

Open this directory in Android Studio with Android SDK Platform 35 and its bundled JDK, or with JDK 17/21, then select **Build > Build APK(s)**. Or, where Gradle 8.9 and Android SDK 35 are configured, run:

```sh
gradle assembleDebug
```

The debug APK is generated at `app/build/outputs/apk/debug/app-debug.apk`. This repository also builds the APK in GitHub Actions on pushes to `main` and when manually started. From a phone, open the repository's **Actions** tab, open the latest successful **Build ULTRON APK** run, and download its `ultron-debug-apk` artifact. To install a locally built APK on a connected device with Android platform-tools:

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The minimum supported Android version is API 23. On-device speech input requires API 31+ and an installed on-device recognition service. Offline speech output depends on an installed offline TTS voice. Neither service is silently replaced with an online provider.
