# Security policy

## Reporting a vulnerability

Please do not open a public issue for a security problem.

Report it privately through one of these channels:

- Email **security@healthlog.dev** with a subject line starting with `[android-sync]`.
- GitHub private vulnerability reporting: open the repository's **Security** tab and choose **Report a vulnerability**.

A useful report contains the app version (shown under Android's app info), the phone model and Android version, steps to reproduce, and the impact you expect. Never include real server addresses, tokens or health data; synthetic values are enough.

## Scope

In scope:

- The app in this repository: pairing, token storage, the network client, the background sync, the manifest and its permissions.
- The release artefacts on GitHub Releases (`healthlog-sync.apk` and its checksum) and the workflows that build them.

Out of scope:

- The HealthLog server and the iOS app. Report those to the [HealthLog project](https://github.com/MBombeck/HealthLog/security).
- Health Connect and Android themselves.
- Findings that need a rooted or otherwise compromised phone, or physical access to an unlocked one.
- The debug build accepting plain HTTP. That is intended for testing against a local server and is stated in the README; the release build accepts HTTPS only.

## What to expect

This project is maintained by one person. The times below are goals, not promises:

- Acknowledgement within 3 working days.
- A first assessment within 10 working days.
- A fix for a confirmed high-severity issue as fast as is practical, usually within 30 days.

You will be kept informed while the issue is open, and credited in the release notes if you wish. There is no bug bounty.

## Coordinated disclosure

Please give us 90 days from your report before publishing details, or until a fixed release is out, whichever comes first. If a fix needs longer, we will tell you why and agree on a new date with you.

## Supported versions

Only the latest release is supported. Fixes ship in a new release; there are no backports.

## What the app does to protect your data

- The access token is encrypted with an AES-256-GCM key that lives in the Android Keystore and never leaves the phone.
- App data is excluded from cloud backup and device transfer. A pairing that arrives on a new phone without its key is dropped.
- Release builds talk HTTPS only. There are no analytics, crash reporting or third-party SDKs that send data anywhere.
- The token can only send Health Connect data to the server and read the sync settings. It is revocable in HealthLog at any time.

## Secrets

The repository stores no secrets. Signing material for releases lives only in GitHub Actions secrets, is written to the runner's temporary directory for the build and deleted afterwards. The job that sees it takes nothing from a shared cache and cannot write to the repository, and every action in the workflows is pinned to a commit.

## Checking a download

Every release APK since v0.1.1 is signed with the same certificate. Its SHA-256 fingerprint, as `apksigner verify --print-certs` prints it:

```
2803341302a37846a381625c0845a576eb5006929de5ed587d0b7a8bd6867144
```

The release workflow stops when an APK has another one.
