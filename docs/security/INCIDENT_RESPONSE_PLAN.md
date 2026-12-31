# PhotonShare — Incident Response Plan

**Last Updated:** 2026-12-29 · **Security Contact:** `[SECURITY_EMAIL]`

Because PhotonShare has **no backend servers or central user-data database**, most incidents involve **application vulnerabilities**, **supply-chain dependency compromises**, or **compromised release signing keys / website hosting**.

## 1. Severity Levels
- **Critical (S0):** Compromised release signing key, malicious code in distributed APK/PWA, remote code execution, or encryption bypass.
- **High (S1):** MITM/auth bypass, path traversal, or repeatable crash/data corruption across devices.
- **Medium (S2):** Local DoS, permission leak, or vulnerable transitive dependency without active exploit.
- **Low (S3):** Hardening improvements or informational findings.

## 2. Response Workflow
1. **Detect & Triage** (`T+0`): Record report/timestamp, affected version (`1.0.0`), and confirm reproducibility privately.
2. **Contain** (`T+0–6 h`): For S0 hosting compromises, take affected Web PWA build offline or roll back; never commit/reuse compromised keys.
3. **Regulatory Assessment (India — Verify With Counsel):**
   - **CERT-In Directions (2022, Sec 70B(6) IT Act):** If operating as a covered body corporate/intermediary/service provider with a reportable ICT incident (e.g., website defacement, compromise, breach), report to `incident@cert-in.org.in` **within 6 hours** of noticing/being brought to notice, and preserve logs where applicable.
   - **DPDP Rules 2025 (Rule 7 — effective May 13, 2027):** Assess whether any personal data held on developer infrastructure (e.g., support emails, future accounts) was breached and follow DPBI/user notification timelines.
   - **EU GDPR (Art. 33–34):** 72-hour supervisory authority assessment if EU controller data is affected.
4. **Remediate & Verify:** Patch root cause, add regression test, rebuild **signed** APK/AAB + Web PWA, rotate keys if compromised.
5. **Communicate & Post-Mortem:** Publish advisory / release notes with affected & fixed versions and root-cause prevention actions.

## 3. Pre-Release Security Testing Checklist
- [ ] `ProtocolVectorsTest` & `TurboAdaptiveEngineTest` pass (Android)
- [ ] `npm test` & `npm run build` pass (Web)
- [ ] Signed R8 release APK tested physically on Android device(s)
- [ ] `SBOM.json` checked for known CVEs and transitive Gradle licences verified
- [ ] `android/keystore.properties` and `.jks` confirmed absent from Git history
