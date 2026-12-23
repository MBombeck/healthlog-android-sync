# Contributing

Thanks for taking the time to contribute. This app reads health data and sends it to someone's own server, so the bar for changes is careful rather than fast. Small, focused pull requests with tests are the easiest to review.

## Building and testing

You need JDK 17 and the Android SDK. Gradle fetches the platform it needs once you have accepted the SDK licences, and its own version and every library version are pinned in the repository.

```sh
./gradlew testGithubDebugUnitTest   # unit tests
./gradlew lintGithubDebug           # lint, errors fail the build
./gradlew assembleGithubDebug assembleGithubRelease
./gradlew testPlayDebugUnitTest lintPlayDebug bundlePlayRelease   # the build for Google Play
```

CI runs the same steps on every pull request and every push to `main`, then starts the release APKs on an emulator and walks them through pairing and a sync ([docs/TESTING.md](docs/TESTING.md)). A pull request is merged only when CI is green.

The sync logic is written against the `HealthSource` interface, so the engine is tested with a fake and needs no device or emulator. New behaviour in `sync/`, `api/` or `health/` comes with a unit test that fails when the rule it checks is broken. A bug fix comes with a regression test that fails without the fix.

For a run on a device, the debug build (`dev.healthlog.sync.debug`) installs next to a release build and accepts plain HTTP, so an emulator can talk to a local HealthLog server at `http://10.0.2.2:3000`.

## What belongs in the app

The app is a feeder. It reads Health Connect and hands records to the server with their id, origin and time zone; the server decides what they mean. Changes that move mapping logic into the app, add screens beyond pairing, status and permissions, or add a dependency need a good reason and an issue first.

Every Health Connect permission must be one the app actually uses, because each one has to be justified in the Play declaration. A new one needs its reason in `play/permissions.md`, and whatever a change sends has to be named in `docs/privacy.md`; tests compare both with the code.

## Dependencies

The list is short on purpose: the Health Connect client, WorkManager, Compose, DataStore, kotlinx.serialization and OkHttp. No Google Play services, no Firebase, no analytics. A new dependency needs a sentence in the pull request on what it does and why the platform is not enough.

## Commits and pull requests

- English, imperative mood, a short subject line: `Hold the change token when a result is unknown`.
- One logical change per commit where practical.
- Every commit carries a `Signed-off-by` line with the author's name and e-mail address (`git commit -s`). With it you certify the [Developer Certificate of Origin 1.1](https://developercertificate.org/): that you wrote the change or otherwise have the right to submit it under the Apache License 2.0.
- No tool attribution lines in commits or files.
- Never commit server addresses, tokens, keystores or real health data. Use `healthlog.example.org` and synthetic values in tests and examples.

## Security issues

Do not file them as issues or pull requests. See [SECURITY.md](SECURITY.md).
