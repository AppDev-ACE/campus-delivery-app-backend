# 15 · DevOps & Environments

## 1. Environments (PDF §6.1)

| | dev | staging | prod |
|---|---|---|---|
| Purpose | Daily development, feature previews | Release candidate, QA, load tests, store review builds | Users |
| Backend | 1 API + 1 worker, small DB | Prod-like (2+2), Multi-AZ off | 2+ API, 2 worker, Multi-AZ, read replica |
| Firebase project | `cda-dev` | `cda-staging` | `cda-prod` |
| Razorpay | Test mode | Test mode (Route enabled) | Live |
| APNs | Sandbox | Sandbox (TestFlight uses production APNs → staging LA sender switches by build) | Production |
| Mobile app id | `…campusdelivery.dev` | `…campusdelivery.staging` | `…campusdelivery` |
| Data | Seeded fixtures | Anonymised prod snapshot (weekly) | Real |

Mobile flavours: Android `productFlavors {dev, staging, prod}`; iOS schemes + `.xcconfig` per env; each has its own `GoogleService-Info.plist` / `google-services.json`, and the app icon carries a badge for non-prod builds.

## 2. CI/CD (GitHub Actions)

### Backend pipeline (`backend.yml`)
1. On every PR: `./gradlew check` (unit + ArchUnit), Testcontainers integration tests (Postgres + Redis), OWASP Dependency-Check, Trivy scan of the image, OpenAPI diff (fails on breaking changes without a version bump).
2. Merge to `main` → build image (tag = git SHA) → deploy to **dev** automatically → Flyway migrate → smoke tests.
3. Release tag `v*` → deploy the same image to **staging** → Maestro E2E + k6 smoke → manual approval (GitHub Environments) → **prod** rolling deploy → post-deploy checks → automatic rollback on failed health/SLO burn.

### Mobile pipeline (`mobile.yml`)
1. On every PR: `npm ci`, `eslint`, `tsc --noEmit`, `jest`, secret scan (gitleaks).
2. Merge to `main` → Fastlane builds dev flavours → Firebase App Distribution (internal testers).
3. Release tag → staging builds → TestFlight + Play Internal testing → Maestro on a device cloud.
4. Manual promote → prod builds → App Store review + Play staged rollout (10% → 50% → 100%, halted on a crash-rate spike in Sentry/Crashlytics).
- OTA updates (CodePush-style) are **not** used for anything touching payments or auth; native changes always go through the stores.

### Rules
- Branch protection: PR review required, all checks green (PDF §8 "every change is reviewed and tested before merging").
- Conventional commits → automatic changelog.

## 3. Secrets
- Cloud secrets manager (AWS Secrets Manager / GCP Secret Manager): Razorpay `key_secret`, `webhook_secret`, Firebase service account, APNs `.p8`, KMS key ids, DB credentials. Rotated yearly or on incident.
- GitHub Actions uses OIDC to the cloud (no long-lived keys). Mobile signing keys live in GitHub encrypted secrets / Fastlane match (private repo).
- Never committed: `.env`, `google-services.json` for prod (injected at build), keystores.

## 4. Monitoring & alerting
- OpenTelemetry → Grafana stack (or Datadog). Sentry for mobile + backend. Crashlytics optional.
- Alerts (PagerDuty / Slack): SLO burns (doc 12), outbox lag, webhook signature failures spike, reconciliation mismatch, Razorpay error rate, APNs/FCM error rate, Postgres CPU > 70%, disk > 80%.
- Business alerts: expiry rate > 25%/h (not enough agents), refund failures, dispute count spike.

## 5. Store release checklist
- **Apple:** Sign in with Apple is *not* required because we only offer a Workspace-restricted login for a specific organisation (App Review guideline 4.8 exemption for organisation accounts). Write this clearly in the review notes and provide a demo SASTRA test account + a test OTP number (Firebase test phone numbers).
- Live Activities capability + Push Notifications + Time Sensitive entitlements; privacy manifest (`PrivacyInfo.xcprivacy` exists; update the data types collected).
- **Google Play:** Data safety form (email, phone, financial info via Razorpay, photos), `POST_PROMOTED_NOTIFICATIONS` explanation, target SDK 36, a test account for review.
- Payments for physical goods/services use Razorpay (allowed; not in-app purchases).
- Privacy policy + Terms URLs hosted; DPDP Act grievance officer contact listed.

## 6. Backups & DR
- Postgres PITR 7 days (prod 35 days), daily snapshots copied to a second region.
- Monthly restore drill in staging; documented runbooks: Razorpay outage, Firebase outage, DB failover, leaked key rotation.
