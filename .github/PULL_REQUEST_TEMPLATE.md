## What and why

<!-- What does this change do, and why is it needed? Link the issue if there is one. -->

## Checklist

- [ ] Tests cover the change, and they fail when the rule they check is broken.
- [ ] `./gradlew testGithubDebugUnitTest lintGithubDebug` passes locally.
- [ ] No new Health Connect permission, or its reason is in `play/permissions.md`; nothing new is sent, or `docs/privacy.md` names it.
- [ ] No new dependency, or the reason is in the description.
- [ ] README and `docs/` are updated where behaviour changed.
- [ ] Every commit is signed off (`git commit -s`, see CONTRIBUTING.md).
- [ ] No server addresses, tokens, keystores or real health data anywhere.
