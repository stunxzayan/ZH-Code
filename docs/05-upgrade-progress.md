# ZH Code upgrade checkpoint

Work branch: `feat/rea-workbench`. This is an implementation checkpoint; the
Android changes are not yet build-verified.

Reviewed both supplied recordings (209 s and 80 s), the public ZappCode
downloads repository, and APK 1.0.521. REA identified the APK SHA-256 as
`ae3ba732e224b226a9427544ed6f0c097a01bd7a2c625127df617cff1bcdeb89` and
inventoried all 428 ZIP members. Local Android tools confirmed its package
`com.zapp.net`, target API 36, and `debuggable=true`. The repository has no
application source; its README describes an older version.

Current changes replace the placeholder dashboard with setup, guarded lane
controls and an authenticated engine workbench; add a per-install device token
and encrypted WireGuard config import; and isolate the engine at port 4097 and
`~/.zh/`. Host scripts no longer scan for or kill unrelated OpenCode processes.
Engine acquisition checks the GitHub release's pinned SHA-256 before extraction.

Remaining before this branch is ready:

- Compile Android and fix compiler/lint findings.
- Add and run lane, host and Android regression tests.
- Verify engine authentication, browser integration, backup and route proof.
- Update the README/roadmap with actual tested behavior and remaining limits.

The existing shell lane smoke test exposed a startup race in its local HTTP
fixture. It will be replaced with deterministic socket tests. No claim of a
working APK is made by this checkpoint.
